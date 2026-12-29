-- ============================================================================
-- Uplift Stage 6 — Subphase 3.D.2 B1: Trigger-Enforced Monotonic state_version
-- & Pre-Migration Compatibility Bump
--
-- Migration: 20260101000008_stage6_monotonic_alarm_version.sql
--
-- Forward-only additive migration (preserves Migrations 001-007 and all data):
-- 1. Acquires SHARE ROW EXCLUSIVE on public.alarms inside one atomic block so
--    no concurrent write or FK cascade can interleave between trigger
--    replacement and the compatibility bump (concurrent SELECT reads remain
--    permitted).
-- 2. Replaces public.alarms_enforce_immutability_and_xid() in place while
--    preserving all immutability checks, SECURITY DEFINER, empty search_path,
--    function revocations, and unconditional last_change_xid stamping via
--    pg_current_xact_id():
--    - INSERT: NEW.state_version := 1
--    - UPDATE: NEW.state_version := OLD.state_version + 1 (explicit RPC updates
--      and FK ON DELETE SET NULL cascades both yield exact OLD + 1 with zero
--      double-increment; regression/skip attempts are overwritten to OLD + 1).
-- 3. Performs a one-time +1 revision bump on all existing remote alarm rows
--    (ORDER BY id ASC) and verifies ROW_COUNT matches the eligible
--    pre-migration remote count. Personal alarm rows are untouched.
-- 4. Wrapped in a single DO block so any failure atomically rolls back both
--    the trigger replacement and every revision bump together.
-- ============================================================================

DO $migration$
DECLARE
    v_expected_count BIGINT;
    v_updated_count BIGINT;
BEGIN
    LOCK TABLE public.alarms IN SHARE ROW EXCLUSIVE MODE;

    CREATE OR REPLACE FUNCTION public.alarms_enforce_immutability_and_xid()
    RETURNS TRIGGER
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = ''
    AS $fn$
    BEGIN
        IF TG_OP = 'INSERT' THEN
            NEW.state_version := 1;
        ELSIF TG_OP = 'UPDATE' THEN
            IF NEW.id IS DISTINCT FROM OLD.id
               OR NEW.alarm_type IS DISTINCT FROM OLD.alarm_type
               OR NEW.requested_by_user_id IS DISTINCT FROM OLD.requested_by_user_id
               OR NEW.recipient_user_id IS DISTINCT FROM OLD.recipient_user_id
               OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
                RAISE EXCEPTION 'ALARM_IMMUTABLE_COLUMN_MODIFIED' USING ERRCODE = 'P0001';
            END IF;

            -- Strictly monotonic per-row revision computed from locked committed OLD row.
            -- Explicit `SET state_version = state_version + 1` and FK cascades both yield OLD + 1.
            NEW.state_version := OLD.state_version + 1;
        END IF;

        -- Always overwrite caller-supplied values with the top-level transaction XID.
        NEW.last_change_xid := pg_current_xact_id();
        RETURN NEW;
    END;
    $fn$;

    REVOKE ALL ON FUNCTION public.alarms_enforce_immutability_and_xid()
        FROM PUBLIC, anon, authenticated;

    SELECT COUNT(*)
    INTO v_expected_count
    FROM public.alarms
    WHERE alarm_type = 'remote';

    -- One-time compatibility bump for all pre-existing remote alarms so any
    -- historical non-version-bumping FK cascade (e.g. circle_id -> NULL) cannot
    -- collide at equal state_version with an existing Android Room cache.
    -- Fires the newly installed trigger -> exact OLD.state_version + 1 + new XID.
    UPDATE public.alarms a
    SET state_version = a.state_version + 1
    FROM (
        SELECT id
        FROM public.alarms
        WHERE alarm_type = 'remote'
        ORDER BY id ASC
        FOR UPDATE
    ) locked
    WHERE a.id = locked.id;

    GET DIAGNOSTICS v_updated_count = ROW_COUNT;

    IF v_updated_count <> v_expected_count THEN
        RAISE EXCEPTION 'MIGRATION_008_PARTIAL_BUMP: expected %, updated %',
            v_expected_count, v_updated_count
            USING ERRCODE = 'P0001';
    END IF;
END;
$migration$;

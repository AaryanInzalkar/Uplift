import type { SupabaseClient } from "npm:@supabase/supabase-js@2";

export interface AuditEventInput {
  actorUserId: string | null;
  targetUserId?: string | null;
  action: string;
  entityType?: string | null;
  entityId?: string | null;
  metadata?: Record<string, unknown>;
}

/**
 * Best-effort audit logger for security-sensitive operations.
 * Never pass tokens, passwords, or raw secrets in metadata.
 */
export async function writeAuditEvent(
  serviceClient: SupabaseClient,
  event: AuditEventInput,
): Promise<void> {
  const { error } = await serviceClient.from("security_audit_events").insert({
    actor_user_id: event.actorUserId,
    target_user_id: event.targetUserId ?? null,
    action: event.action,
    entity_type: event.entityType ?? null,
    entity_id: event.entityId ?? null,
    metadata: event.metadata ?? {},
  });

  if (error) {
    console.error("audit_event_insert_error", { action: event.action, code: error.code });
  }
}

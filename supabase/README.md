# Uplift Local Supabase Backend (Stage 3)

## Pinned Tooling
- **Supabase CLI:** `supabase@3.7.0` (`npx --yes supabase@3.7.0`)
- **Runtime:** Docker Desktop (local PostgreSQL, Auth/GoTrue, Storage, Mailpit, Edge Runtime)
- **Hosted projects:** None in Stage 3. All development and verification run locally.

## Common Commands
From the repository root:

```powershell
# Start local stack (PostgreSQL :54322, API :54321, Studio :54323, Mailpit :54324)
npx --yes supabase@3.7.0 start

# Check local URLs and anon key (copy ONLY the local anon key into untracked local.properties)
npx --yes supabase@3.7.0 status

# Reset database and replay all migrations cleanly
npx --yes supabase@3.7.0 db reset

# Serve Stage 3 Edge Functions locally (JWTs are verified internally in each function)
npx --yes supabase@3.7.0 functions serve --no-verify-jwt

# Stop local stack
npx --yes supabase@3.7.0 stop
```

## Email Verification & Password Recovery (Mailpit)
- Local email confirmation is enabled (`[auth.email].enable_confirmations = true`).
- All confirmation and password-recovery emails are captured locally at **http://127.0.0.1:54324** (Mailpit API: `http://127.0.0.1:54324/api/v1/messages`).
- Allowed redirect URIs:
  - `uplift://auth-callback`
  - `uplift://auth-callback?flow=signup`
  - `uplift://auth-callback?flow=recovery`

## Security Notes
- Never commit `local.properties`, `.env`, `.env.*`, `google-services.json`, or `service_role` keys.
- `profile-avatars` is a private bucket with zero direct client write policies; uploads go exclusively through `upload-avatar` (byte size + magic-byte validation).
- `devices` has zero direct client write policies; registration, token rebinding, and revocation go exclusively through `register-device`.
- `check_and_increment_rate_limit`, `upsert_device_registration`, and `revoke_device_registration` are `service_role`-only RPCs.

## Running Backend Tests
```powershell
# 1. RLS & privilege negative test suite
Get-Content supabase/tests/stage3_rls_negative_test.sql -Raw | docker exec -i supabase_db_uplift-local psql -U postgres -d postgres -v ON_ERROR_STOP=1

# 2. Concurrency, token rebinding, rate limiting & avatar security test suite
node supabase/tests/stage3_concurrency_test.mjs
```

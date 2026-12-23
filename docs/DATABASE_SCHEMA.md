# Uplift — Backend Database Schema & Security Specification

**Document Type:** Backend Database Schema and Security Specification  
**Version:** 1.0  
**Product:** Uplift  
**Platform:** Android first  
**Backend:** Supabase  
**Database:** PostgreSQL  
**Authentication:** Supabase Auth  
**Server-side Logic:** Supabase Edge Functions  
**Push Notifications:** Firebase Cloud Messaging (FCM)  
**Related Documents:** Uplift PRD v1.0, TRD v1.0, App Flow v1.0, UI/UX Design Brief v1.0  
**Audience:** Backend engineers, database architects, Android developers, and AI coding agents  
**Status:** Proposed MVP database architecture

---

# 1. Purpose

This document defines the complete proposed backend database structure for Uplift.

It translates the product and technical requirements into a relational database design that can be implemented using Supabase and PostgreSQL.

The document specifies:

- All database tables.
- Columns and PostgreSQL data types.
- Primary keys and foreign keys.
- Relationships between entities.
- Database constraints.
- Indexes.
- Authentication and session management.
- Role-based and relationship-based permissions.
- Row Level Security (RLS).
- User data ownership.
- Alarm request and scheduling records.
- Circle membership.
- Task management.
- Nudges and reminders.
- Personalised celebrations.
- Gamification and leaderboards.
- Notifications.
- Backend security requirements.
- Data deletion and retention.
- API responsibilities.

The goal is to establish a backend structure that an AI coding agent can implement without inventing database relationships or security assumptions.

---

# 2. Backend Architecture

## 2.1 Selected Backend Stack

| Component | Technology | Responsibility |
|---|---|---|
| Authentication | Supabase Auth | Registration, login, sessions |
| Database | PostgreSQL | Persistent application data |
| Backend functions | Supabase Edge Functions | Trusted business logic |
| File storage | Supabase Storage | Shared media and user-uploaded assets |
| Push notifications | Firebase Cloud Messaging | Android push delivery |
| Realtime updates | Supabase Realtime | Selected live activity updates |
| Android local database | Room | Device-local alarm and media state |

## 2.2 High-Level Architecture

```mermaid
flowchart TD
    A[Android Application] --> B[Supabase Auth]
    A --> C[Supabase Edge Functions]
    A <--> D[(PostgreSQL)]
    A <--> E[Supabase Storage]

    C --> D
    C --> F[Firebase Cloud Messaging]

    F --> G[Recipient Android Device]
    G --> H[Request Validation]
    H --> I[Android AlarmManager]
    I --> J[Local Alarm Execution]

    J --> K[Wake-up Confirmation]
    K --> C

    G <--> L[Room Local Database]
```

## 2.3 Architectural Principles

1. PostgreSQL is the primary source of truth for server-side application data.
2. Supabase Auth manages user identity and authentication sessions.
3. Edge Functions handle sensitive business operations.
4. RLS protects database records from unauthorised access.
5. The Android application never receives privileged backend credentials.
6. Remote alarms are scheduled and executed locally on the recipient's device.
7. The backend records scheduling confirmation from the recipient's device.
8. XP and leaderboard values are generated from trusted backend events.
9. Personal user data remains private by default.
10. Every operation that can be retried must be designed to prevent duplicate effects.

## 2.4 Database Naming Conventions

Use the following conventions:

- Table names: lowercase plural snake_case.
- Column names: lowercase snake_case.
- Primary keys: `id`, except for composite-key tables.
- Foreign keys: `<entity>_id` or `<entity>_user_id`.
- Timestamps: `TIMESTAMPTZ`.
- Identifiers: `UUID`.
- Boolean columns: `BOOLEAN`.
- Structured configuration: `JSONB` only when the structure genuinely requires flexibility.
- Every main entity must have a clearly defined owner or access relationship.

Use UTC for timestamps.

Store the relevant IANA timezone identifier separately whenever the intended local time matters, for example `Asia/Kolkata`.

---

# 3. Database Design Overview

The backend is divided into the following functional domains.

| Domain | Main tables |
|---|---|
| User and authentication | profiles, user_settings |
| User preferences | user_settings, notification_preferences |
| Circles | circles, circle_members, circle_invites |
| Devices | devices |
| User relationships | user_blocks, user_mutes |
| Remote alarm permissions | remote_alarm_settings, alarm_permissions, alarm_quiet_windows |
| Alarm management | alarms, alarm_deliveries, alarm_followups, alarm_events |
| Tasks | task_lists, task_list_members, tasks, task_assignments, task_comments |
| Reminders | reminders |
| Nudges | nudge_templates, nudges |
| Media | media_assets |
| Celebrations | celebration_preferences |
| Notifications | notifications |
| Social activity | circle_activities |
| Gamification | xp_events, achievement_definitions, user_achievements |
| Challenges | challenge_definitions, challenge_participants |
| Analytics | daily_stats |
| Security | idempotency_keys, security_audit_events |

The MVP should use a modular relational schema rather than multiple databases or microservices.

---

# 4. Authentication and User Identity

## 4.1 Authentication Provider

Use Supabase Auth.

The `auth.users` table is managed by Supabase and must not be recreated inside the application's public schema.

Supabase Auth handles:

- User registration.
- Email and password authentication.
- Password hashing.
- Email verification.
- Password recovery.
- JWT issuance.
- Refresh tokens.
- Session management.
- Logout and session revocation.

The application must never store plain-text passwords.

## 4.2 User Identity Relationship

Every registered account has one corresponding record in `public.profiles`.

Relationship:

```text
auth.users
    |
    | One-to-One
    |
public.profiles
```

The profile ID must always match the corresponding Supabase Auth user ID.

Use:

`profiles.id = auth.users.id`

## 4.3 Authentication Flow

1. User registers through Supabase Auth.
2. Supabase creates a record in `auth.users`.
3. A database trigger creates the corresponding profile.
4. User verifies email if verification is enabled.
5. User logs in.
6. Supabase issues an access token and refresh token.
7. Android client uses the access token for authenticated requests.
8. Expired sessions are refreshed through the Supabase Auth client.
9. Logout revokes the session as appropriate and clears local user-specific data.

## 4.4 Session Security

- Never store passwords in application tables.
- Never store raw access tokens in PostgreSQL.
- Never expose refresh tokens to other users.
- Persist client session material using platform-appropriate secure storage.
- Do not log access tokens or refresh tokens.
- Handle token expiration and session revocation.
- Clear user-specific local data on logout/account switching.
- Require recent authentication for sensitive account changes where appropriate.

Supabase owns the authentication session lifecycle. Do not create a parallel custom session system unless a future requirement justifies it.

---

# 5. Core User Tables

## 5.1 Table: `profiles`

Stores basic user profile information.

| Column | PostgreSQL Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK, FK to auth.users.id | User ID |
| username | TEXT | UNIQUE case-insensitive | Unique username |
| display_name | TEXT | NOT NULL | Display name |
| bio | TEXT | NULL | Optional profile description |
| avatar_path | TEXT | NULL | Avatar storage path |
| created_at | TIMESTAMPTZ | NOT NULL | Account creation time |
| updated_at | TIMESTAMPTZ | NOT NULL | Last profile update |

Primary Key:

`id`

Foreign Key:

`id REFERENCES auth.users(id) ON DELETE CASCADE`

Rules:

- Username must be unique regardless of letter case.
- Display name must not be empty.
- Avatar is optional.
- A user can update only their own profile.
- Public profile visibility is limited to self and permitted Circle relationships.
- Do not store passwords or authentication tokens here.

## 5.2 Table: `user_settings`

Stores general application preferences.

| Column | Type | Constraints | Description |
|---|---|---|---|
| user_id | UUID | PK, FK | User |
| timezone_id | TEXT | NOT NULL | IANA timezone |
| locale | TEXT | NOT NULL | Preferred locale |
| theme | TEXT | CHECK | light, dark, system |
| week_starts_on | SMALLINT | CHECK 0–6 | Week start day |
| created_at | TIMESTAMPTZ | NOT NULL | Creation time |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Primary Key: `user_id`

Foreign Key:

`user_id REFERENCES profiles(id) ON DELETE CASCADE`

Recommended default:

- Theme: `system`
- Timezone: device timezone during initial setup
- Locale: device locale

## 5.3 Table: `notification_preferences`

Stores notification preferences by category.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Preference record |
| user_id | UUID | FK, NOT NULL | User |
| category | TEXT | NOT NULL | Notification category |
| enabled | BOOLEAN | NOT NULL DEFAULT TRUE | Whether enabled |
| sound_enabled | BOOLEAN | NOT NULL DEFAULT TRUE | Sound preference |
| vibration_enabled | BOOLEAN | NOT NULL DEFAULT TRUE | Vibration preference |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Possible categories:

- alarm_updates
- circle_activity
- invitations
- task_updates
- nudges
- reminders
- celebrations
- system

Unique constraint:

`UNIQUE(user_id, category)`

The operating system's notification permission must also be checked. Database preference alone does not guarantee delivery.

---

# 6. Circle Database Structure

Circles are private groups that form the social foundation of Uplift.

The database must support multiple Circles per user.

## 6.1 Table: `circles`

Stores Circle information.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Circle ID |
| name | TEXT | NOT NULL | Circle name |
| description | TEXT | NULL | Description |
| image_path | TEXT | NULL | Circle image |
| owner_user_id | UUID | FK, NOT NULL | Circle owner |
| created_at | TIMESTAMPTZ | NOT NULL | Creation time |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Foreign Key:

`owner_user_id REFERENCES profiles(id)`

Rules:

- Circle owner must also be a Circle member.
- A Circle must have at least one owner.
- Circle name cannot be empty.
- Only authorised owners/admins can change Circle information.
- Circle membership must be checked before accessing Circle data.

## 6.2 Table: `circle_members`

Connects users and Circles.

This is a many-to-many relationship.

```text
Users <----> Circle Members <----> Circles
```

| Column | Type | Constraints | Description |
|---|---|---|---|
| circle_id | UUID | PK, FK | Circle |
| user_id | UUID | PK, FK | Member |
| role | TEXT | NOT NULL | owner/admin/member |
| joined_at | TIMESTAMPTZ | NOT NULL | Join time |

Composite Primary Key:

`PRIMARY KEY(circle_id, user_id)`

Foreign Keys:

- `circle_id REFERENCES circles(id) ON DELETE CASCADE`
- `user_id REFERENCES profiles(id) ON DELETE CASCADE`

Roles:

| Role | Permissions |
|---|---|
| owner | Full Circle management |
| admin | Delegated management |
| member | Normal Circle participation |

Rules:

- A user can belong to multiple Circles.
- A Circle can contain multiple users.
- A Circle cannot be accessed by non-members.
- Leaving a Circle removes future access to its protected content.
- Removing a member must immediately invalidate their access.
- Membership does not automatically grant remote alarm permission.
- Membership does not automatically expose personal tasks.

The owner/member relationship must be enforced transactionally by backend logic.

## 6.3 Table: `circle_invites`

Stores Circle invitation records.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Invitation ID |
| circle_id | UUID | FK, NOT NULL | Target Circle |
| created_by | UUID | FK, NOT NULL | Creator |
| token_hash | TEXT | UNIQUE, NOT NULL | Hashed invitation token |
| expires_at | TIMESTAMPTZ | NOT NULL | Expiration |
| max_uses | INTEGER | NOT NULL | Maximum uses |
| uses_count | INTEGER | NOT NULL DEFAULT 0 | Current uses |
| status | TEXT | NOT NULL | active/revoked/expired |
| created_at | TIMESTAMPTZ | NOT NULL | Creation time |

Foreign Keys:

- `circle_id REFERENCES circles(id) ON DELETE CASCADE`
- `created_by REFERENCES profiles(id)`

Rules:

- Only Circle owners/admins can create invitations.
- Only valid and unexpired invitations can be accepted.
- Invitation tokens must be high-entropy.
- Store only the token hash.
- Revoke or expire links when required.
- Validate usage limits transactionally.
- Never expose private Circle information before invitation validation.

---

# 7. Device Management

## 7.1 Table: `devices`

Stores registered devices associated with users.

One user can have multiple devices.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Device ID |
| user_id | UUID | FK, NOT NULL | Device owner |
| platform | TEXT | NOT NULL | android/ios |
| device_name | TEXT | NULL | User/device label |
| fcm_token | TEXT | UNIQUE, NOT NULL | Push token |
| app_version | TEXT | NULL | Installed version |
| os_version | TEXT | NULL | OS version |
| is_primary_alarm_device | BOOLEAN | DEFAULT FALSE | Primary alarm device |
| notifications_enabled | BOOLEAN | DEFAULT TRUE | App-reported state |
| exact_alarm_available | BOOLEAN | DEFAULT FALSE | Reported capability |
| last_seen_at | TIMESTAMPTZ | NULL | Last active |
| revoked_at | TIMESTAMPTZ | NULL | Token/device revocation |
| created_at | TIMESTAMPTZ | NOT NULL | Registration time |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Foreign Key:

`user_id REFERENCES profiles(id) ON DELETE CASCADE`

Rules:

- FCM tokens must be refreshed when they change.
- Invalid FCM tokens must be removed or revoked.
- A device can belong to only one user at a time.
- A user may have multiple registered devices.
- Only the device owner can read/update their own device record.
- Device capability fields are informational; backend must not treat stale client-reported permissions as current proof.

For the MVP, choose one primary alarm device for each user to avoid the same remote alarm ringing simultaneously on multiple devices.

---

# 8. User Relationship and Abuse Controls

## 8.1 Table: `user_blocks`

Stores user blocking relationships.

| Column | Type | Constraints | Description |
|---|---|---|---|
| blocker_user_id | UUID | PK, FK | User initiating block |
| blocked_user_id | UUID | PK, FK | Blocked user |
| created_at | TIMESTAMPTZ | NOT NULL | Block time |

Primary Key:

`PRIMARY KEY(blocker_user_id, blocked_user_id)`

Rules:

- A user cannot block themselves.
- Blocked users cannot send nudges or remote alarm requests.
- Blocking must be enforced by backend functions.
- UI filtering alone is not sufficient.

## 8.2 Table: `user_mutes`

Stores muted user relationships.

| Column | Type | Constraints | Description |
|---|---|---|---|
| muter_user_id | UUID | PK, FK | User muting |
| muted_user_id | UUID | PK, FK | Muted user |
| created_at | TIMESTAMPTZ | NOT NULL | Mute time |

Rules:

- Muting affects notification delivery/visibility according to product policy.
- Muting does not automatically revoke remote alarm permission.
- A user can mute and unmute someone at any time.

---

# 9. Remote Alarm Permission System

This is one of the most security-sensitive parts of Uplift.

Circle membership and permission to schedule remote alarms must remain separate.

## 9.1 Table: `remote_alarm_settings`

Stores recipient-wide remote alarm preferences.

One record per user.

| Column | Type | Constraints | Description |
|---|---|---|---|
| user_id | UUID | PK, FK | Recipient |
| remote_alarms_enabled | BOOLEAN | NOT NULL DEFAULT TRUE | Global master switch |
| daily_limit | INTEGER | NOT NULL | Maximum daily requests |
| minimum_interval_minutes | INTEGER | NOT NULL | Minimum gap |
| max_days_ahead | INTEGER | NOT NULL | Scheduling horizon |
| allow_recurring | BOOLEAN | NOT NULL DEFAULT FALSE | Recurring permission |
| follow_up_enabled | BOOLEAN | NOT NULL DEFAULT FALSE | Follow-up preference |
| follow_up_delay_minutes | INTEGER | NULL | Follow-up delay |
| confirmation_method | TEXT | NOT NULL | maths/one_tap |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Foreign Key:

`user_id REFERENCES profiles(id) ON DELETE CASCADE`

Rules:

- Recipient controls these settings.
- Disabling remote alarms rejects all new requests.
- Follow-up settings cannot be overridden by the sender.
- All values must be validated by the backend.
- The app must not rely solely on client-side enforcement.

## 9.2 Table: `alarm_quiet_windows`

Stores protected sleep periods.

A user may configure multiple quiet windows.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Quiet window ID |
| user_id | UUID | FK, NOT NULL | User |
| start_time | TIME | NOT NULL | Local start |
| end_time | TIME | NOT NULL | Local end |
| days_of_week | SMALLINT[] | NOT NULL | Selected weekdays |
| enabled | BOOLEAN | DEFAULT TRUE | Whether active |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Foreign Key:

`user_id REFERENCES profiles(id) ON DELETE CASCADE`

Rules:

- Store times as local clock times.
- Interpret them using the recipient's saved timezone.
- Support windows that cross midnight.
- Backend must validate weekday values.
- A quiet window must not be bypassed by a sender.

## 9.3 Table: `alarm_permissions`

Stores permission granted by a recipient to a specific sender.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Permission ID |
| recipient_user_id | UUID | FK, NOT NULL | User receiving alarm |
| sender_user_id | UUID | FK, NOT NULL | User allowed to schedule |
| enabled | BOOLEAN | DEFAULT TRUE | Permission state |
| allow_recurring | BOOLEAN | DEFAULT FALSE | Recurring permission |
| daily_limit_override | INTEGER | NULL | Per-contact daily override |
| minimum_interval_override | INTEGER | NULL | Per-contact interval |
| max_days_ahead_override | INTEGER | NULL | Per-contact scheduling horizon |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |
| revoked_at | TIMESTAMPTZ | NULL | Revocation time |

Unique Constraint:

`UNIQUE(recipient_user_id, sender_user_id)`

Rules:

- Recipient creates and controls this permission.
- Sender cannot create or modify their own permission.
- Permission is separate from Circle membership.
- A recipient may revoke permission at any time.
- Backend checks this permission before every remote alarm request.
- A blocked sender must also be rejected.
- Per-contact limits cannot exceed recipient-wide protections.
- Permission revocation invalidates pending requests and prevents future requests.

---

# 10. Alarm Database Structure

## 10.1 Alarm State Model

Use these states:

| Status | Meaning |
|---|---|
| `pending_device` | Request created; waiting for recipient device |
| `scheduled` | Recipient device confirmed local scheduling |
| `scheduling_failed` | Device could not schedule |
| `cancel_requested` | Cancellation sent; device confirmation pending |
| `cancelled` | Alarm cancelled |
| `triggered` | Alarm began ringing |
| `completed` | Wake-up confirmation completed |
| `unconfirmed` | Alarm stopped without confirmation |
| `expired` | Request expired before scheduling |
| `rejected` | Request rejected by permissions or policy |

Do not treat a backend request being accepted as proof that an alarm has been scheduled.

## 10.2 Table: `alarms`

Stores personal and remote alarm records.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Alarm ID |
| alarm_type | TEXT | NOT NULL | personal/remote |
| requested_by_user_id | UUID | FK, NOT NULL | Sender/requester |
| recipient_user_id | UUID | FK, NOT NULL | Alarm recipient |
| circle_id | UUID | FK, NULL | Optional associated Circle (for Circle-attributed celebrations, activity & XP) |
| scheduled_at | TIMESTAMPTZ | NOT NULL | Intended instant |
| timezone_id | TEXT | NOT NULL | Intended local timezone |
| label | TEXT | NULL | Alarm label/message |
| repeat_rule | JSONB | NULL | Recurrence configuration |
| confirmation_method | TEXT | NOT NULL | maths/one_tap |
| status | TEXT | NOT NULL | Alarm state |
| request_expires_at | TIMESTAMPTZ | NULL | Request expiry |
| scheduled_device_id | UUID | FK, NULL | Device confirming schedule |
| device_scheduled_at | TIMESTAMPTZ | NULL | Device confirmation time |
| follow_up_enabled | BOOLEAN | DEFAULT FALSE | Recipient follow-up preference |
| follow_up_delay_minutes | INTEGER | NULL | Follow-up delay |
| triggered_at | TIMESTAMPTZ | NULL | Ringing time |
| stopped_at | TIMESTAMPTZ | NULL | Alarm stop time |
| confirmed_at | TIMESTAMPTZ | NULL | Wake-up confirmation |
| idempotency_key | TEXT | NULL | Duplicate prevention |
| created_at | TIMESTAMPTZ | NOT NULL | Creation time |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Foreign Keys:

- `requested_by_user_id REFERENCES profiles(id)`
- `recipient_user_id REFERENCES profiles(id)`
- `scheduled_device_id REFERENCES devices(id)`

Rules:

- Personal alarm: requester and recipient must be the same user.
- Remote alarm: requester and recipient must be different users.
- Remote alarm must have a valid recipient permission at creation and at device processing.
- Only recipient device confirmation allows `scheduled` status.
- The sender cannot directly update recipient-side alarm state.
- An alarm must have an explicit timezone.
- Recurrence must be validated server-side.
- A maths challenge is never required to stop a ringing alarm.
- XP is awarded only after confirmed wake-up.

## 10.3 Table: `alarm_deliveries`

Tracks delivery and scheduling acknowledgement for each target device.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Delivery record |
| alarm_id | UUID | FK, NOT NULL | Alarm |
| device_id | UUID | FK, NOT NULL | Target device |
| status | TEXT | NOT NULL | Delivery status |
| fcm_message_id | TEXT | NULL | FCM message reference |
| sent_at | TIMESTAMPTZ | NULL | Send time |
| received_at | TIMESTAMPTZ | NULL | Device acknowledgement |
| scheduled_at | TIMESTAMPTZ | NULL | Local schedule acknowledgement |
| failed_at | TIMESTAMPTZ | NULL | Failure time |
| failure_code | TEXT | NULL | Safe failure category |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Unique Constraint:

`UNIQUE(alarm_id, device_id)`

Possible statuses:

- queued
- sent
- received
- scheduled
- failed
- cancel_requested
- cancelled

This table distinguishes FCM delivery attempts from successful local scheduling.

## 10.4 Table: `alarm_followups`

Stores recipient-controlled follow-up alarm records.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Follow-up ID |
| alarm_id | UUID | FK, UNIQUE | Parent alarm |
| recipient_user_id | UUID | FK, NOT NULL | Recipient |
| device_id | UUID | FK, NULL | Target device |
| scheduled_at | TIMESTAMPTZ | NOT NULL | Follow-up time |
| status | TEXT | NOT NULL | scheduled/cancelled/triggered/completed |
| triggered_at | TIMESTAMPTZ | NULL | Trigger time |
| cancelled_at | TIMESTAMPTZ | NULL | Cancellation |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Rules:

- Follow-up is enabled only if recipient configured it beforehand.
- Sender cannot change follow-up delay.
- Successful wake-up confirmation cancels follow-up.
- Follow-up scheduling happens locally.
- Follow-up is subject to Sleep Shield protections.

## 10.5 Table: `alarm_events`

Stores an immutable audit trail of alarm events.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Event ID |
| alarm_id | UUID | FK, NOT NULL | Alarm |
| actor_user_id | UUID | FK, NULL | User causing event |
| device_id | UUID | FK, NULL | Related device |
| event_type | TEXT | NOT NULL | Event name |
| metadata | JSONB | NOT NULL DEFAULT '{}' | Sanitised metadata |
| created_at | TIMESTAMPTZ | NOT NULL | Event time |

Example events:

- alarm_request_created
- alarm_request_dispatched
- device_received_request
- local_schedule_confirmed
- local_schedule_failed
- alarm_cancel_requested
- alarm_cancel_confirmed
- alarm_triggered
- alarm_stopped
- wakeup_confirmed
- wakeup_unconfirmed
- followup_scheduled
- followup_cancelled

Rules:

- Events must not be silently overwritten.
- Metadata must not contain secrets.
- Event history is used for debugging and state auditing.
- Client applications must not directly insert arbitrary alarm events.

---

# 11. Task Management Tables

## 11.1 Table: `task_lists`

Stores personal and shared task lists.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | List ID |
| owner_user_id | UUID | FK, NOT NULL | List owner |
| circle_id | UUID | FK, NULL | Associated Circle |
| name | TEXT | NOT NULL | List name |
| description | TEXT | NULL | Optional description |
| scope | TEXT | NOT NULL | personal/shared |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Foreign Keys:

- `owner_user_id REFERENCES profiles(id)`
- `circle_id REFERENCES circles(id)`

Rules:

- Personal lists must have no Circle association.
- Shared lists must belong to a Circle in the MVP.
- Shared list access is explicitly controlled.
- Circle membership does not automatically grant task-list access.
- Personal lists remain private.

## 11.2 Table: `task_list_members`

Controls access to shared task lists.

| Column | Type | Constraints | Description |
|---|---|---|---|
| task_list_id | UUID | PK, FK | List |
| user_id | UUID | PK, FK | User |
| role | TEXT | NOT NULL | owner/editor/member |
| joined_at | TIMESTAMPTZ | NOT NULL | Join time |

Composite Primary Key:

`PRIMARY KEY(task_list_id, user_id)`

Roles:

- owner
- editor
- member

Rules:

- Owner has full control.
- Editor can create and edit tasks.
- Member can perform permitted task actions.
- Only explicitly added members can access shared lists.

## 11.3 Table: `tasks`

Stores individual task records.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Task ID |
| task_list_id | UUID | FK, NOT NULL | Parent list |
| created_by_user_id | UUID | FK, NOT NULL | Creator |
| title | TEXT | NOT NULL | Task title |
| description | TEXT | NULL | Task details |
| status | TEXT | NOT NULL | open/in_progress/completed/cancelled |
| priority | TEXT | NOT NULL | low/normal/high |
| due_at | TIMESTAMPTZ | NULL | Due date |
| completed_by_user_id | UUID | FK, NULL | Completing user |
| completed_at | TIMESTAMPTZ | NULL | Completion time |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Rules:

- Every task belongs to exactly one task list.
- Personal tasks belong to a private personal list.
- Shared tasks belong to a shared list.
- Task access follows task-list membership.
- Completed tasks must have a completion time and completing user where applicable.
- Completion XP is generated by trusted backend logic.
- A duplicate completion must not create duplicate XP.

## 11.4 Table: `task_assignments`

Stores task assignments.

| Column | Type | Constraints | Description |
|---|---|---|---|
| task_id | UUID | PK, FK | Task |
| user_id | UUID | PK, FK | Assigned user |
| assigned_by_user_id | UUID | FK, NOT NULL | Assigning user |
| assigned_at | TIMESTAMPTZ | NOT NULL | Assignment time |

Composite Primary Key:

`PRIMARY KEY(task_id, user_id)`

Rules:

- Assigned user must have access to the shared list.
- Assignment permissions are checked server-side.
- One task may be assigned to multiple users if supported by the product rules.

## 11.5 Table: `task_comments`

Optional lightweight comments for shared tasks.

Full chat is outside Version 1.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Comment ID |
| task_id | UUID | FK, NOT NULL | Task |
| user_id | UUID | FK, NOT NULL | Author |
| content | TEXT | NOT NULL | Comment |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |
| updated_at | TIMESTAMPTZ | NOT NULL | Update |

Rules:

- Only users with access to the shared list can read or create comments.
- No general-purpose direct messaging is included.
- Apply length limits and abuse controls.

If task comments are not implemented in the first release, this table can be deferred without affecting the task-list architecture.

> **Approved Decision (v1.0 Alignment):** Basic text comments on shared tasks **are included in Version 1**. File attachments and advanced discussion features are deferred.

---

# 12. Reminders and Nudges

## 12.1 Table: `reminders`

Stores scheduled reminders.

A reminder can be personal or a scheduled nudge to another user.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Reminder ID |
| owner_user_id | UUID | FK, NOT NULL | Creator |
| recipient_user_id | UUID | FK, NULL | Optional recipient |
| reminder_type | TEXT | NOT NULL | self/nudge |
| message | TEXT | NOT NULL | Reminder content |
| timezone_id | TEXT | NOT NULL | Local timezone |
| recurrence_rule | JSONB | NULL | Repeat configuration |
| next_fire_at | TIMESTAMPTZ | NULL | Next trigger |
| starts_at | TIMESTAMPTZ | NOT NULL | Start time |
| ends_at | TIMESTAMPTZ | NULL | Optional end |
| enabled | BOOLEAN | DEFAULT TRUE | Active state |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |
| updated_at | TIMESTAMPTZ | NOT NULL | Update |

Rules:

- Self reminder has no external recipient.
- Nudge reminder must have a valid recipient.
- Recipient preferences must be checked for scheduled nudges.
- Validate recurrence rules server-side.
- Timezone changes must be handled deliberately.
- A reminder generates a notification or a nudge instance; it does not itself function as a full-screen alarm.

## 12.2 Table: `nudge_templates`

Stores predefined nudge messages.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Template ID |
| code | TEXT | UNIQUE, NOT NULL | Template code |
| title | TEXT | NOT NULL | Template title |
| message | TEXT | NOT NULL | Default message |
| icon_name | TEXT | NULL | Suggested icon |
| active | BOOLEAN | DEFAULT TRUE | Availability |
| display_order | INTEGER | DEFAULT 0 | Sort order |

Examples:

- drink_water
- start_studying
- take_break
- go_for_walk
- prepare_for_tomorrow

Templates can be seeded as database records or served as versioned application configuration.

## 12.3 Table: `nudges`

Stores individual nudge instances.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Nudge ID |
| sender_user_id | UUID | FK, NOT NULL | Sender |
| recipient_user_id | UUID | FK, NOT NULL | Recipient |
| circle_id | UUID | FK, NULL | Shared Circle context |
| template_id | UUID | FK, NULL | Template |
| source_reminder_id | UUID | FK, NULL | Scheduled reminder |
| message | TEXT | NOT NULL | Message content |
| status | TEXT | NOT NULL | sent/delivered/expired |
| response | TEXT | NULL | done/later/dismissed |
| responded_at | TIMESTAMPTZ | NULL | Response time |
| expires_at | TIMESTAMPTZ | NULL | Expiration |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Rules:

- Sender and recipient must be different users.
- Sender and recipient must have an allowed relationship.
- Blocks, mutes, and recipient settings must be checked.
- Apply frequency/rate limits.
- Recipient can respond Done or Later.
- Response must be idempotent.
- A nudge is not proof of task completion.

---

# 13. Media and Celebration Tables

## 13.1 Media Storage Principle

Uplift supports:

- Built-in images.
- Built-in GIFs.
- Built-in videos.
- Built-in audio.
- User-selected phone media.
- Optional Circle-shared celebration media.

Do not store large media files directly inside PostgreSQL.

Store files in Supabase Storage and keep their metadata in PostgreSQL.

### Local-only media

A user's own gallery selection may remain exclusively on their device.

In that case:

- The actual content URI/file reference stays in Android Room.
- The media file is not uploaded automatically.
- The backend does not receive the raw media.
- The user must explicitly choose to share the media with a Circle.
- Circle sharing requires an upload and appropriate access permissions.

## 13.2 Table: `media_assets`

Stores metadata for built-in or uploaded media.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Asset ID |
| owner_user_id | UUID | FK, NULL | Uploader |
| circle_id | UUID | FK, NULL | Shared Circle |
| source | TEXT | NOT NULL | built_in/user_upload |
| visibility | TEXT | NOT NULL | catalog/private/shared_circle |
| media_type | TEXT | NOT NULL | image/gif/video/audio |
| bucket_name | TEXT | NOT NULL | Storage bucket |
| storage_path | TEXT | NOT NULL | File path |
| mime_type | TEXT | NOT NULL | MIME type |
| file_size_bytes | BIGINT | NOT NULL | File size |
| duration_ms | BIGINT | NULL | Audio/video duration |
| checksum | TEXT | NULL | Integrity value |
| status | TEXT | NOT NULL | processing/active/removed |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Rules:

- Built-in media has no user owner.
- User-uploaded media must have an owner.
- Shared Circle media must have a Circle reference.
- File type and size must be validated.
- Storage object access must follow database ownership.
- Never create publicly accessible URLs for private user media.
- Apply media moderation and licensing rules to built-in content.

## 13.3 Table: `celebration_preferences`

Stores celebration selection and settings.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Preference ID |
| user_id | UUID | FK, NOT NULL | User |
| device_id | UUID | FK, NOT NULL | Device |
| circle_id | UUID | FK, NULL | Circle override |
| media_asset_id | UUID | FK, NULL | Selected server-side asset |
| media_source | TEXT | NOT NULL | built_in/cloud_upload/device_local/none |
| local_media_key | TEXT | NULL | Opaque local reference |
| share_with_circle | BOOLEAN | NOT NULL DEFAULT FALSE | Explicit opt-in to share uploaded media with Circle |
| enabled | BOOLEAN | DEFAULT TRUE | Celebration enabled |
| audio_enabled | BOOLEAN | DEFAULT FALSE | Audio preference |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Rules:

- One global preference per user/device.
- Optional per-Circle overrides.
- A Circle override takes priority over global preference.
- Global disabled state disables celebrations even if an override exists.
- Device-local media must not be represented by an accessible cloud path.
- For `device_local`, the actual URI/file reference remains inside Room. Device-local overrides are **allowed** for a specific `circle_id` when `share_with_circle = FALSE`.
- Circle-shared media (`share_with_circle = TRUE`) must use an eligible server-side media asset (`cloud_upload` or `built_in`).
- A user may change preferences at any time.

Unique rules:

- One global record for each user/device.
- One override per user/device/Circle.

---

# 14. Notifications and Circle Activity

## 14.1 Table: `notifications`

Stores the in-app notification inbox.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Notification ID |
| recipient_user_id | UUID | FK, NOT NULL | Notification recipient |
| actor_user_id | UUID | FK, NULL | User causing event |
| category | TEXT | NOT NULL | alarm/circle/task/nudge/system |
| title | TEXT | NOT NULL | Notification title |
| body | TEXT | NOT NULL | Notification message |
| data | JSONB | NOT NULL DEFAULT '{}' | Safe deep-link metadata |
| dedupe_key | TEXT | NULL | Duplicate prevention |
| read_at | TIMESTAMPTZ | NULL | Read time |
| expires_at | TIMESTAMPTZ | NULL | Expiration |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Rules:

- Only the recipient can read their inbox.
- Notification creation is server-side.
- The client can mark its own notifications as read.
- Do not expose sensitive information in push notification payloads.
- Notification delivery and notification inbox persistence are separate operations.
- Use deduplication for retried events.

## 14.2 Table: `circle_activities`

Stores safe activity summaries visible to Circle members.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Activity ID |
| circle_id | UUID | FK, NOT NULL | Circle |
| actor_user_id | UUID | FK, NULL | Actor |
| target_user_id | UUID | FK, NULL | Target |
| event_type | TEXT | NOT NULL | Activity category |
| entity_type | TEXT | NULL | Related entity type |
| entity_id | UUID | NULL | Related entity ID |
| summary | JSONB | NOT NULL DEFAULT '{}' | Sanitised summary |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Examples:

- member_joined
- wakeup_confirmed
- task_completed
- challenge_completed
- achievement_earned

Rules:

- Only explicitly shareable events appear here.
- Do not expose private task descriptions.
- Do not expose private alarm settings.
- Circle membership is required to read the activity.
- Activity creation is controlled by backend logic.

---

# 15. Gamification Database Structure

XP must be generated by trusted backend events.

A client must never be allowed to submit an arbitrary XP amount.

## 15.1 Table: `xp_events`

Stores individual earned XP events.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | XP event ID |
| user_id | UUID | FK, NOT NULL | User earning XP |
| circle_id | UUID | FK, NULL | Associated Circle |
| source_type | TEXT | NOT NULL | task/alarm/challenge/bonus |
| source_id | UUID | NULL | Related record |
| event_key | TEXT | UNIQUE, NOT NULL | Deduplication key |
| points | INTEGER | NOT NULL | Points awarded |
| metadata | JSONB | DEFAULT '{}' | Safe event information |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Rules:

- Only trusted Edge Functions can create XP events.
- The same source event must not award points twice.
- XP must be based on validated activity.
- Alarm dismissal alone must not award wake-up XP.
- Repetitive actions must have reward caps.
- Negative adjustment events may be used for corrections with an auditable reason.
- Existing XP events should not be silently overwritten.

## 15.2 Table: `achievement_definitions`

Stores achievement definitions.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Achievement ID |
| code | TEXT | UNIQUE, NOT NULL | Unique achievement code |
| name | TEXT | NOT NULL | Achievement name |
| description | TEXT | NOT NULL | Description |
| icon_name | TEXT | NULL | Icon |
| criteria | JSONB | NOT NULL | Unlock rules |
| active | BOOLEAN | DEFAULT TRUE | Availability |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Examples:

- first_task_completed
- first_confirmed_wakeup
- three_day_streak
- ten_tasks_completed
- first_circle_challenge

## 15.3 Table: `user_achievements`

Tracks user achievement progress.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Record ID |
| user_id | UUID | FK, NOT NULL | User |
| achievement_id | UUID | FK, NOT NULL | Achievement |
| progress | NUMERIC | DEFAULT 0 | Current progress |
| earned_at | TIMESTAMPTZ | NULL | Unlock time |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Unique Constraint:

`UNIQUE(user_id, achievement_id)`

Rules:

- Progress is calculated using trusted events.
- Achievement unlocks happen server-side.
- Users cannot directly grant themselves achievements.

## 15.4 Table: `challenge_definitions`

Stores challenge definitions.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Challenge ID |
| circle_id | UUID | FK, NULL | Circle challenge |
| created_by_user_id | UUID | FK, NULL | Creator |
| scope | TEXT | NOT NULL | global/circle |
| title | TEXT | NOT NULL | Challenge title |
| description | TEXT | NOT NULL | Details |
| criteria | JSONB | NOT NULL | Completion rules |
| reward_xp | INTEGER | NOT NULL | XP reward |
| starts_at | TIMESTAMPTZ | NOT NULL | Start |
| ends_at | TIMESTAMPTZ | NOT NULL | End |
| active | BOOLEAN | DEFAULT TRUE | Availability |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Rules:

- Circle challenges must reference a Circle.
- Circle membership must be checked.
- Challenge completion criteria must be validated server-side.
- Do not trust client-reported completion.

## 15.5 Table: `challenge_participants`

Tracks user participation in challenges.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Participation ID |
| challenge_id | UUID | FK, NOT NULL | Challenge |
| user_id | UUID | FK, NOT NULL | Participant |
| progress | NUMERIC | DEFAULT 0 | Current progress |
| status | TEXT | NOT NULL | joined/completed/expired |
| joined_at | TIMESTAMPTZ | NOT NULL | Join time |
| completed_at | TIMESTAMPTZ | NULL | Completion time |
| reward_xp_event_id | UUID | FK, NULL | Reward event |

Unique Constraint:

`UNIQUE(challenge_id, user_id)`

Rules:

- A user can participate only once per challenge.
- XP reward must be idempotent.
- Expired challenges must not accept completion events.

## 15.6 Table: `daily_stats`

Stores derived daily productivity summaries.

| Column | Type | Constraints | Description |
|---|---|---|---|
| user_id | UUID | PK, FK | User |
| local_date | DATE | PK | User-local date |
| timezone_id | TEXT | NOT NULL | Timezone used |
| tasks_completed | INTEGER | DEFAULT 0 | Task count |
| confirmed_wakeups | INTEGER | DEFAULT 0 | Confirmed wake-ups |
| nudges_sent | INTEGER | DEFAULT 0 | Nudges sent |
| nudges_received | INTEGER | DEFAULT 0 | Nudges received |
| xp_earned | INTEGER | DEFAULT 0 | Daily XP |
| updated_at | TIMESTAMPTZ | NOT NULL | Last update |

Composite Primary Key:

`PRIMARY KEY(user_id, local_date)`

Rules:

- This is an aggregate/derived table.
- `xp_events`, tasks, and alarm events remain the source of truth.
- Reconciliation must be possible.
- Do not use this table as the only record of actual activity.

---

# 16. Idempotency and Security Audit Tables

## 16.1 Table: `idempotency_keys`

Prevents duplicate operations when clients retry requests.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Record ID |
| user_id | UUID | FK, NOT NULL | Requesting user |
| operation | TEXT | NOT NULL | Operation name |
| idempotency_key | TEXT | NOT NULL | Client key |
| request_hash | TEXT | NOT NULL | Request fingerprint |
| response_status | INTEGER | NULL | Previous response status |
| response_body | JSONB | NULL | Safe response snapshot |
| expires_at | TIMESTAMPTZ | NOT NULL | Expiry |
| created_at | TIMESTAMPTZ | NOT NULL | Creation |

Unique Constraint:

`UNIQUE(user_id, operation, idempotency_key)`

Rules:

- The same key and same request must return the existing result.
- The same key with a different request payload must be rejected.
- Apply this to remote alarms, task completion, XP rewards, and other retryable operations.
- Avoid storing secrets in response snapshots.

## 16.2 Table: `security_audit_events`

Stores sensitive security-related actions.

| Column | Type | Constraints | Description |
|---|---|---|---|
| id | UUID | PK | Event ID |
| actor_user_id | UUID | FK, NULL | Actor |
| target_user_id | UUID | FK, NULL | Target |
| action | TEXT | NOT NULL | Action name |
| entity_type | TEXT | NULL | Related entity type |
| entity_id | UUID | NULL | Related entity |
| metadata | JSONB | NOT NULL DEFAULT '{}' | Sanitised metadata |
| created_at | TIMESTAMPTZ | NOT NULL | Event time |

Examples:

- remote_alarm_permission_granted
- remote_alarm_permission_revoked
- user_blocked
- circle_member_removed
- circle_role_changed
- account_deletion_requested
- device_revoked

Rules:

- Client users must not directly write audit records.
- Access should be tightly restricted.
- Do not store passwords, tokens, or full FCM credentials in metadata.
- Retain records according to the security and privacy policy.

---

# 17. PostgreSQL Data Types and Constraints

Use the following conventions consistently.

| Data | PostgreSQL Type | Reason |
|---|---|---|
| IDs | UUID | Stable unique identifiers |
| User IDs | UUID | Match Supabase Auth |
| Names | TEXT | Flexible text |
| Descriptions | TEXT | Variable-length content |
| Flags | BOOLEAN | True/false values |
| Timestamps | TIMESTAMPTZ | Timezone-aware absolute instants |
| Dates | DATE | Local reporting dates |
| Local clock times | TIME | Quiet windows/reminder times |
| Counts | INTEGER | Standard quantities |
| File sizes | BIGINT | Large media files |
| Structured config | JSONB | Flexible recurrence/challenge rules |
| Scores | INTEGER | XP points |
| Progress | NUMERIC | Flexible progress quantities |
| Arrays | SMALLINT[] | Weekday selection |

## 17.1 Constraints

Use:

- `PRIMARY KEY`
- `FOREIGN KEY`
- `NOT NULL`
- `UNIQUE`
- `CHECK`
- Partial unique indexes
- Composite keys where relationships require them

Do not depend exclusively on frontend validation.

Every sensitive validation must happen inside PostgreSQL constraints, trusted backend functions, or both.

## 17.2 Enumerated Status Values

For the MVP, string columns with CHECK constraints or PostgreSQL ENUMs may be used.

Recommended controlled values:

### Circle roles
- owner
- admin
- member

### Alarm types
- personal
- remote

### Alarm statuses
- pending_device
- scheduled
- scheduling_failed
- cancel_requested
- cancelled
- triggered
- completed
- unconfirmed
- expired
- rejected

### Task statuses
- open
- in_progress
- completed
- cancelled

### Task priorities
- low
- normal
- high

### Reminder types
- self
- nudge

### Nudge responses
- done
- later
- dismissed

### Media types
- image
- gif
- video
- audio

### Media sources
- built_in
- cloud_upload
- device_local
- none

### Challenge scope
- global
- circle

Avoid uncontrolled free-form status values.

---

# 18. Database Relationships

The major database relationships are described below.

## 18.1 User Relationships

```text
auth.users
    |
    | 1:1
    |
profiles
    |
    | 1:1
    |
user_settings
```

One authentication user has one application profile.

## 18.2 Circles

```text
profiles
    |
    | 1:N
    |
circle_members
    |
    | N:1
    |
circles
```

A user can join many Circles.

A Circle can contain many users.

## 18.3 Shared Tasks

```text
circles
    |
    | 1:N
    |
task_lists
    |
    | 1:N
    |
tasks
    |
    | 1:N
    |
task_assignments
```

A shared task list belongs to one Circle.

A task belongs to one list.

A task may have multiple assignments.

Task-list membership independently controls access.

## 18.4 Remote Alarms

```text
profiles
    |
    | 1:N
    |
alarm_permissions
    |
    | recipient / sender relationship
    |
alarms
    |
    | 1:N
    |
alarm_deliveries
    |
    | 1:1 or 1:N
    |
devices
```

The recipient grants the alarm permission.

The sender requests an alarm.

The recipient device schedules it locally.

## 18.5 Gamification

```text
profiles
    |
    | 1:N
    |
xp_events
    |
    | Aggregate
    |
leaderboards
```

Leaderboards are calculated from trusted XP events, not manually editable user scores.

## 18.6 Media

```text
profiles
    |
    | 1:N
    |
media_assets
    |
    | 1:N
    |
celebration_preferences
```

Built-in assets may have no user owner.

User-uploaded assets must have an owner.

Circle-shared assets require Circle access checks.

---

# 19. Recommended SQL Schema

The following SQL is the proposed starting migration for a fresh Supabase project.

It is intentionally divided into sections for readability.

Use version-controlled migrations. Review and test this schema in a development project before applying it to production.

The following assumes Supabase's `auth` schema and the `gen_random_uuid()` function are available.

## 19.1 Create Application Tables

~~~sql
-- =========================================================
-- UPLIFT INITIAL DATABASE SCHEMA
-- PostgreSQL / Supabase
-- =========================================================

-- PROFILES
CREATE TABLE public.profiles (
    id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    username TEXT NOT NULL,
    display_name TEXT NOT NULL,
    bio TEXT,
    avatar_path TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX profiles_username_lower_unique
ON public.profiles (LOWER(username));


-- USER SETTINGS
CREATE TABLE public.user_settings (
    user_id UUID PRIMARY KEY REFERENCES public.profiles(id) ON DELETE CASCADE,
    timezone_id TEXT NOT NULL DEFAULT 'UTC',
    locale TEXT NOT NULL DEFAULT 'en',
    theme TEXT NOT NULL DEFAULT 'system'
        CHECK (theme IN ('light', 'dark', 'system')),
    week_starts_on SMALLINT NOT NULL DEFAULT 1
        CHECK (week_starts_on BETWEEN 0 AND 6),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- NOTIFICATION PREFERENCES
CREATE TABLE public.notification_preferences (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    category TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    sound_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    vibration_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, category)
);


-- CIRCLES
CREATE TABLE public.circles (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name TEXT NOT NULL,
    description TEXT,
    image_path TEXT,
    owner_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- CIRCLE MEMBERS
CREATE TABLE public.circle_members (
    circle_id UUID NOT NULL REFERENCES public.circles(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    role TEXT NOT NULL DEFAULT 'member'
        CHECK (role IN ('owner', 'admin', 'member')),
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (circle_id, user_id)
);


-- CIRCLE INVITATIONS
CREATE TABLE public.circle_invites (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    circle_id UUID NOT NULL REFERENCES public.circles(id) ON DELETE CASCADE,
    created_by UUID NOT NULL REFERENCES public.profiles(id),
    token_hash TEXT NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    max_uses INTEGER NOT NULL DEFAULT 1 CHECK (max_uses > 0),
    uses_count INTEGER NOT NULL DEFAULT 0 CHECK (uses_count >= 0),
    status TEXT NOT NULL DEFAULT 'active'
        CHECK (status IN ('active', 'revoked', 'expired')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- DEVICES
CREATE TABLE public.devices (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    platform TEXT NOT NULL CHECK (platform IN ('android', 'ios')),
    device_name TEXT,
    fcm_token TEXT NOT NULL UNIQUE,
    app_version TEXT,
    os_version TEXT,
    is_primary_alarm_device BOOLEAN NOT NULL DEFAULT FALSE,
    notifications_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    exact_alarm_available BOOLEAN NOT NULL DEFAULT FALSE,
    last_seen_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- USER BLOCKS
CREATE TABLE public.user_blocks (
    blocker_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    blocked_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (blocker_user_id, blocked_user_id),
    CHECK (blocker_user_id <> blocked_user_id)
);


-- USER MUTES
CREATE TABLE public.user_mutes (
    muter_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    muted_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (muter_user_id, muted_user_id),
    CHECK (muter_user_id <> muted_user_id)
);


-- GLOBAL REMOTE ALARM SETTINGS
CREATE TABLE public.remote_alarm_settings (
    user_id UUID PRIMARY KEY REFERENCES public.profiles(id) ON DELETE CASCADE,
    remote_alarms_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    daily_limit INTEGER NOT NULL DEFAULT 3 CHECK (daily_limit >= 0),
    minimum_interval_minutes INTEGER NOT NULL DEFAULT 30
        CHECK (minimum_interval_minutes >= 0),
    max_days_ahead INTEGER NOT NULL DEFAULT 7 CHECK (max_days_ahead >= 0),
    allow_recurring BOOLEAN NOT NULL DEFAULT FALSE,
    follow_up_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    follow_up_delay_minutes INTEGER
        CHECK (follow_up_delay_minutes IS NULL OR follow_up_delay_minutes > 0),
    confirmation_method TEXT NOT NULL DEFAULT 'maths'
        CHECK (confirmation_method IN ('maths', 'one_tap')),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- QUIET WINDOWS
CREATE TABLE public.alarm_quiet_windows (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    start_time TIME NOT NULL,
    end_time TIME NOT NULL,
    days_of_week SMALLINT[] NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- PER-CONTACT ALARM PERMISSIONS
CREATE TABLE public.alarm_permissions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    sender_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    allow_recurring BOOLEAN NOT NULL DEFAULT FALSE,
    daily_limit_override INTEGER
        CHECK (daily_limit_override IS NULL OR daily_limit_override >= 0),
    minimum_interval_override INTEGER
        CHECK (minimum_interval_override IS NULL OR minimum_interval_override >= 0),
    max_days_ahead_override INTEGER
        CHECK (max_days_ahead_override IS NULL OR max_days_ahead_override >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at TIMESTAMPTZ,
    UNIQUE (recipient_user_id, sender_user_id),
    CHECK (recipient_user_id <> sender_user_id)
);


-- ALARMS
CREATE TABLE public.alarms (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_type TEXT NOT NULL CHECK (alarm_type IN ('personal', 'remote')),
    requested_by_user_id UUID NOT NULL REFERENCES public.profiles(id),
    recipient_user_id UUID NOT NULL REFERENCES public.profiles(id),
    circle_id UUID REFERENCES public.circles(id) ON DELETE SET NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    timezone_id TEXT NOT NULL,
    label TEXT,
    repeat_rule JSONB,
    confirmation_method TEXT NOT NULL DEFAULT 'maths'
        CHECK (confirmation_method IN ('maths', 'one_tap')),
    status TEXT NOT NULL DEFAULT 'pending_device'
        CHECK (status IN (
            'pending_device',
            'scheduled',
            'scheduling_failed',
            'cancel_requested',
            'cancelled',
            'triggered',
            'completed',
            'unconfirmed',
            'expired',
            'rejected'
        )),
    request_expires_at TIMESTAMPTZ,
    scheduled_device_id UUID REFERENCES public.devices(id) ON DELETE SET NULL,
    device_scheduled_at TIMESTAMPTZ,
    follow_up_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    follow_up_delay_minutes INTEGER,
    triggered_at TIMESTAMPTZ,
    stopped_at TIMESTAMPTZ,
    confirmed_at TIMESTAMPTZ,
    idempotency_key TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CHECK (
        (alarm_type = 'personal' AND requested_by_user_id = recipient_user_id)
        OR
        (alarm_type = 'remote' AND requested_by_user_id <> recipient_user_id)
    ),

    CHECK (
        follow_up_delay_minutes IS NULL OR follow_up_delay_minutes > 0
    ),

    CHECK (
        status <> 'scheduled'
        OR (
            scheduled_device_id IS NOT NULL
            AND device_scheduled_at IS NOT NULL
        )
    )
);


-- ALARM DEVICE DELIVERIES
CREATE TABLE public.alarm_deliveries (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_id UUID NOT NULL REFERENCES public.alarms(id) ON DELETE CASCADE,
    device_id UUID NOT NULL REFERENCES public.devices(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'queued'
        CHECK (status IN (
            'queued',
            'sent',
            'received',
            'scheduled',
            'failed',
            'cancel_requested',
            'cancelled'
        )),
    fcm_message_id TEXT,
    sent_at TIMESTAMPTZ,
    received_at TIMESTAMPTZ,
    scheduled_at TIMESTAMPTZ,
    failed_at TIMESTAMPTZ,
    failure_code TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (alarm_id, device_id)
);


-- ALARM FOLLOW-UPS
CREATE TABLE public.alarm_followups (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_id UUID NOT NULL UNIQUE REFERENCES public.alarms(id) ON DELETE CASCADE,
    recipient_user_id UUID NOT NULL REFERENCES public.profiles(id),
    device_id UUID REFERENCES public.devices(id) ON DELETE SET NULL,
    scheduled_at TIMESTAMPTZ NOT NULL,
    status TEXT NOT NULL DEFAULT 'scheduled'
        CHECK (status IN ('scheduled', 'cancelled', 'triggered', 'completed')),
    triggered_at TIMESTAMPTZ,
    cancelled_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- ALARM EVENTS
CREATE TABLE public.alarm_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_id UUID NOT NULL REFERENCES public.alarms(id) ON DELETE CASCADE,
    actor_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    device_id UUID REFERENCES public.devices(id) ON DELETE SET NULL,
    event_type TEXT NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- TASK LISTS
CREATE TABLE public.task_lists (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE RESTRICT,
    circle_id UUID REFERENCES public.circles(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    description TEXT,
    scope TEXT NOT NULL CHECK (scope IN ('personal', 'shared')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CHECK (
        (scope = 'personal' AND circle_id IS NULL)
        OR
        (scope = 'shared' AND circle_id IS NOT NULL)
    )
);


-- SHARED TASK LIST MEMBERS
CREATE TABLE public.task_list_members (
    task_list_id UUID NOT NULL REFERENCES public.task_lists(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    role TEXT NOT NULL DEFAULT 'member'
        CHECK (role IN ('owner', 'editor', 'member')),
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (task_list_id, user_id)
);


-- TASKS
CREATE TABLE public.tasks (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    task_list_id UUID NOT NULL REFERENCES public.task_lists(id) ON DELETE CASCADE,
    created_by_user_id UUID NOT NULL REFERENCES public.profiles(id),
    title TEXT NOT NULL,
    description TEXT,
    status TEXT NOT NULL DEFAULT 'open'
        CHECK (status IN ('open', 'in_progress', 'completed', 'cancelled')),
    priority TEXT NOT NULL DEFAULT 'normal'
        CHECK (priority IN ('low', 'normal', 'high')),
    due_at TIMESTAMPTZ,
    completed_by_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    completed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CHECK (
        (status = 'completed' AND completed_at IS NOT NULL)
        OR status <> 'completed'
    )
);


-- TASK ASSIGNMENTS
CREATE TABLE public.task_assignments (
    task_id UUID NOT NULL REFERENCES public.tasks(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    assigned_by_user_id UUID NOT NULL REFERENCES public.profiles(id),
    assigned_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (task_id, user_id)
);


-- OPTIONAL TASK COMMENTS
CREATE TABLE public.task_comments (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    task_id UUID NOT NULL REFERENCES public.tasks(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.profiles(id),
    content TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- REMINDERS
CREATE TABLE public.reminders (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    recipient_user_id UUID REFERENCES public.profiles(id) ON DELETE CASCADE,
    reminder_type TEXT NOT NULL CHECK (reminder_type IN ('self', 'nudge')),
    message TEXT NOT NULL,
    timezone_id TEXT NOT NULL,
    recurrence_rule JSONB,
    next_fire_at TIMESTAMPTZ,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CHECK (
        (reminder_type = 'self' AND recipient_user_id IS NULL)
        OR
        (reminder_type = 'nudge'
            AND recipient_user_id IS NOT NULL
            AND recipient_user_id <> owner_user_id)
    )
);


-- NUDGE TEMPLATES
CREATE TABLE public.nudge_templates (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code TEXT NOT NULL UNIQUE,
    title TEXT NOT NULL,
    message TEXT NOT NULL,
    icon_name TEXT,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    display_order INTEGER NOT NULL DEFAULT 0
);


-- NUDGES
CREATE TABLE public.nudges (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    sender_user_id UUID NOT NULL REFERENCES public.profiles(id),
    recipient_user_id UUID NOT NULL REFERENCES public.profiles(id),
    circle_id UUID REFERENCES public.circles(id) ON DELETE SET NULL,
    template_id UUID REFERENCES public.nudge_templates(id) ON DELETE SET NULL,
    source_reminder_id UUID REFERENCES public.reminders(id) ON DELETE SET NULL,
    message TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'sent'
        CHECK (status IN ('sent', 'delivered', 'expired')),
    response TEXT
        CHECK (response IS NULL OR response IN ('done', 'later', 'dismissed')),
    responded_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CHECK (sender_user_id <> recipient_user_id)
);


-- MEDIA ASSETS
CREATE TABLE public.media_assets (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_user_id UUID REFERENCES public.profiles(id) ON DELETE CASCADE,
    circle_id UUID REFERENCES public.circles(id) ON DELETE CASCADE,
    source TEXT NOT NULL CHECK (source IN ('built_in', 'user_upload')),
    visibility TEXT NOT NULL
        CHECK (visibility IN ('catalog', 'private', 'shared_circle')),
    media_type TEXT NOT NULL
        CHECK (media_type IN ('image', 'gif', 'video', 'audio')),
    bucket_name TEXT NOT NULL,
    storage_path TEXT NOT NULL,
    mime_type TEXT NOT NULL,
    file_size_bytes BIGINT NOT NULL CHECK (file_size_bytes >= 0),
    duration_ms BIGINT CHECK (duration_ms IS NULL OR duration_ms >= 0),
    checksum TEXT,
    status TEXT NOT NULL DEFAULT 'processing'
        CHECK (status IN ('processing', 'active', 'removed')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CHECK (
        (source = 'built_in' AND owner_user_id IS NULL)
        OR
        (source = 'user_upload' AND owner_user_id IS NOT NULL)
    ),

    CHECK (
        (visibility = 'shared_circle' AND circle_id IS NOT NULL)
        OR
        (visibility <> 'shared_circle' AND circle_id IS NULL)
    )
);


-- CELEBRATION PREFERENCES
CREATE TABLE public.celebration_preferences (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    device_id UUID NOT NULL REFERENCES public.devices(id) ON DELETE CASCADE,
    circle_id UUID REFERENCES public.circles(id) ON DELETE CASCADE,
    media_asset_id UUID REFERENCES public.media_assets(id) ON DELETE SET NULL,
    media_source TEXT NOT NULL DEFAULT 'none'
        CHECK (media_source IN (
            'built_in',
            'cloud_upload',
            'device_local',
            'none'
        )),
    local_media_key TEXT,
    share_with_circle BOOLEAN NOT NULL DEFAULT FALSE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    audio_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CHECK (
        (media_source IN ('built_in', 'cloud_upload') AND media_asset_id IS NOT NULL
            AND local_media_key IS NULL)
        OR
        (media_source = 'device_local' AND media_asset_id IS NULL
            AND local_media_key IS NOT NULL AND share_with_circle = FALSE)
        OR
        (media_source = 'none' AND media_asset_id IS NULL
            AND local_media_key IS NULL AND share_with_circle = FALSE)
    )
);


-- NOTIFICATIONS
CREATE TABLE public.notifications (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    actor_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    category TEXT NOT NULL,
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    data JSONB NOT NULL DEFAULT '{}'::JSONB,
    dedupe_key TEXT,
    read_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- CIRCLE ACTIVITIES
CREATE TABLE public.circle_activities (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    circle_id UUID NOT NULL REFERENCES public.circles(id) ON DELETE CASCADE,
    actor_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    target_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    event_type TEXT NOT NULL,
    entity_type TEXT,
    entity_id UUID,
    summary JSONB NOT NULL DEFAULT '{}'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- XP EVENTS
CREATE TABLE public.xp_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    circle_id UUID REFERENCES public.circles(id) ON DELETE SET NULL,
    source_type TEXT NOT NULL,
    source_id UUID,
    event_key TEXT NOT NULL UNIQUE,
    points INTEGER NOT NULL CHECK (points <> 0),
    metadata JSONB NOT NULL DEFAULT '{}'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- ACHIEVEMENT DEFINITIONS
CREATE TABLE public.achievement_definitions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    icon_name TEXT,
    criteria JSONB NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);


-- USER ACHIEVEMENTS
CREATE TABLE public.user_achievements (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    achievement_id UUID NOT NULL REFERENCES public.achievement_definitions(id),
    progress NUMERIC NOT NULL DEFAULT 0,
    earned_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, achievement_id)
);


-- CHALLENGE DEFINITIONS
CREATE TABLE public.challenge_definitions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    circle_id UUID REFERENCES public.circles(id) ON DELETE CASCADE,
    created_by_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    scope TEXT NOT NULL CHECK (scope IN ('global', 'circle')),
    title TEXT NOT NULL,
    description TEXT NOT NULL,
    criteria JSONB NOT NULL,
    reward_xp INTEGER NOT NULL CHECK (reward_xp >= 0),
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CHECK (
        (scope = 'global' AND circle_id IS NULL)
        OR
        (scope = 'circle' AND circle_id IS NOT NULL)
    ),

    CHECK (ends_at > starts_at)
);


-- CHALLENGE PARTICIPANTS
CREATE TABLE public.challenge_participants (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    challenge_id UUID NOT NULL REFERENCES public.challenge_definitions(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    progress NUMERIC NOT NULL DEFAULT 0,
    status TEXT NOT NULL DEFAULT 'joined'
        CHECK (status IN ('joined', 'completed', 'expired')),
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ,
    reward_xp_event_id UUID REFERENCES public.xp_events(id) ON DELETE SET NULL,
    UNIQUE (challenge_id, user_id)
);


-- DAILY STATS
CREATE TABLE public.daily_stats (
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    local_date DATE NOT NULL,
    timezone_id TEXT NOT NULL,
    tasks_completed INTEGER NOT NULL DEFAULT 0,
    confirmed_wakeups INTEGER NOT NULL DEFAULT 0,
    nudges_sent INTEGER NOT NULL DEFAULT 0,
    nudges_received INTEGER NOT NULL DEFAULT 0,
    xp_earned INTEGER NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, local_date)
);


-- IDEMPOTENCY KEYS
CREATE TABLE public.idempotency_keys (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    operation TEXT NOT NULL,
    idempotency_key TEXT NOT NULL,
    request_hash TEXT NOT NULL,
    response_status INTEGER,
    response_body JSONB,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, operation, idempotency_key)
);


-- SECURITY AUDIT EVENTS
CREATE TABLE public.security_audit_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    target_user_id UUID REFERENCES public.profiles(id) ON DELETE SET NULL,
    action TEXT NOT NULL,
    entity_type TEXT,
    entity_id UUID,
    metadata JSONB NOT NULL DEFAULT '{}'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
~~~

---

# 20. Database Indexes

Indexes are important for performance and should be created based on actual query patterns.

The following indexes are recommended for the MVP.

~~~sql
-- PROFILES
CREATE UNIQUE INDEX profiles_username_lower_unique
ON public.profiles (LOWER(username));


-- CIRCLE MEMBERSHIP
CREATE INDEX circle_members_user_idx
ON public.circle_members (user_id);

CREATE INDEX circle_members_circle_role_idx
ON public.circle_members (circle_id, role);


-- CIRCLE INVITATIONS
CREATE INDEX circle_invites_circle_status_expiry_idx
ON public.circle_invites (circle_id, status, expires_at);


-- DEVICES
CREATE INDEX devices_user_active_idx
ON public.devices (user_id)
WHERE revoked_at IS NULL;

CREATE UNIQUE INDEX devices_one_primary_alarm_device_idx
ON public.devices (user_id)
WHERE is_primary_alarm_device = TRUE AND revoked_at IS NULL;


-- BLOCKS AND MUTES
CREATE INDEX user_blocks_blocked_user_idx
ON public.user_blocks (blocked_user_id);

CREATE INDEX user_mutes_muted_user_idx
ON public.user_mutes (muted_user_id);


-- ALARM PERMISSIONS
CREATE INDEX alarm_permissions_sender_idx
ON public.alarm_permissions (sender_user_id, enabled);

CREATE INDEX alarm_permissions_recipient_idx
ON public.alarm_permissions (recipient_user_id, enabled);


-- ALARMS
CREATE INDEX alarms_recipient_schedule_idx
ON public.alarms (recipient_user_id, scheduled_at);

CREATE INDEX alarms_sender_created_idx
ON public.alarms (requested_by_user_id, created_at DESC);

CREATE INDEX alarms_recipient_status_idx
ON public.alarms (recipient_user_id, status);

CREATE UNIQUE INDEX alarms_idempotency_idx
ON public.alarms (requested_by_user_id, idempotency_key)
WHERE idempotency_key IS NOT NULL;


-- ALARM DELIVERIES
CREATE INDEX alarm_deliveries_device_status_idx
ON public.alarm_deliveries (device_id, status);

CREATE INDEX alarm_deliveries_alarm_status_idx
ON public.alarm_deliveries (alarm_id, status);


-- ALARM EVENTS
CREATE INDEX alarm_events_alarm_created_idx
ON public.alarm_events (alarm_id, created_at);


-- TASK LISTS
CREATE INDEX task_lists_owner_idx
ON public.task_lists (owner_user_id);

CREATE INDEX task_lists_circle_idx
ON public.task_lists (circle_id)
WHERE circle_id IS NOT NULL;


-- TASK LIST MEMBERS
CREATE INDEX task_list_members_user_idx
ON public.task_list_members (user_id);


-- TASKS
CREATE INDEX tasks_list_status_due_idx
ON public.tasks (task_list_id, status, due_at);

CREATE INDEX tasks_creator_idx
ON public.tasks (created_by_user_id);


-- ASSIGNMENTS
CREATE INDEX task_assignments_user_idx
ON public.task_assignments (user_id);


-- REMINDERS
CREATE INDEX reminders_due_idx
ON public.reminders (next_fire_at)
WHERE enabled = TRUE;


-- NUDGES
CREATE INDEX nudges_recipient_created_idx
ON public.nudges (recipient_user_id, created_at DESC);

CREATE INDEX nudges_sender_created_idx
ON public.nudges (sender_user_id, created_at DESC);


-- MEDIA
CREATE INDEX media_assets_owner_idx
ON public.media_assets (owner_user_id);

CREATE INDEX media_assets_circle_idx
ON public.media_assets (circle_id)
WHERE circle_id IS NOT NULL;


-- CELEBRATION PREFERENCES
CREATE UNIQUE INDEX celebration_global_device_unique
ON public.celebration_preferences (user_id, device_id)
WHERE circle_id IS NULL;

CREATE UNIQUE INDEX celebration_circle_device_unique
ON public.celebration_preferences (user_id, device_id, circle_id)
WHERE circle_id IS NOT NULL;


-- NOTIFICATIONS
CREATE INDEX notifications_user_created_idx
ON public.notifications (recipient_user_id, created_at DESC);

CREATE INDEX notifications_unread_idx
ON public.notifications (recipient_user_id, created_at DESC)
WHERE read_at IS NULL;

CREATE UNIQUE INDEX notifications_dedupe_unique
ON public.notifications (recipient_user_id, dedupe_key)
WHERE dedupe_key IS NOT NULL;


-- CIRCLE ACTIVITY
CREATE INDEX circle_activities_circle_created_idx
ON public.circle_activities (circle_id, created_at DESC);


-- XP
CREATE INDEX xp_events_user_created_idx
ON public.xp_events (user_id, created_at DESC);

CREATE INDEX xp_events_circle_created_idx
ON public.xp_events (circle_id, created_at DESC)
WHERE circle_id IS NOT NULL;


-- ACHIEVEMENTS
CREATE INDEX user_achievements_user_idx
ON public.user_achievements (user_id, earned_at DESC);


-- CHALLENGES
CREATE INDEX challenge_definitions_active_period_idx
ON public.challenge_definitions (active, starts_at, ends_at);

CREATE INDEX challenge_participants_user_idx
ON public.challenge_participants (user_id);


-- IDEMPOTENCY
CREATE INDEX idempotency_expiry_idx
ON public.idempotency_keys (expires_at);


-- SECURITY AUDIT
CREATE INDEX security_audit_actor_created_idx
ON public.security_audit_events (actor_user_id, created_at DESC);
~~~

Note: If this schema is installed exactly as written above, the unique username index is already created in the initial table section. Do not create it twice in the same migration. Keep only one definition in the final migration.

---

# 21. Automatic Timestamp Management

Tables with `updated_at` should automatically update that value whenever a record changes.

Recommended trigger:

~~~sql
CREATE OR REPLACE FUNCTION public.set_updated_at()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$;

CREATE TRIGGER profiles_updated_at
BEFORE UPDATE ON public.profiles
FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

CREATE TRIGGER user_settings_updated_at
BEFORE UPDATE ON public.user_settings
FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

CREATE TRIGGER circles_updated_at
BEFORE UPDATE ON public.circles
FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

CREATE TRIGGER devices_updated_at
BEFORE UPDATE ON public.devices
FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

CREATE TRIGGER alarms_updated_at
BEFORE UPDATE ON public.alarms
FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

CREATE TRIGGER tasks_updated_at
BEFORE UPDATE ON public.tasks
FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();

CREATE TRIGGER task_lists_updated_at
BEFORE UPDATE ON public.task_lists
FOR EACH ROW EXECUTE FUNCTION public.set_updated_at();
~~~

Apply the same trigger to other tables containing `updated_at`.

---

# 22. Automatic Profile Creation

When Supabase Auth creates an account, the corresponding application profile should be created automatically.

Example trigger:

~~~sql
CREATE OR REPLACE FUNCTION public.handle_new_user()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    INSERT INTO public.profiles (
        id,
        username,
        display_name
    )
    VALUES (
        NEW.id,
        'user_' || SUBSTRING(NEW.id::TEXT, 1, 8),
        COALESCE(NEW.raw_user_meta_data ->> 'display_name', 'New User')
    )
    ON CONFLICT (id) DO NOTHING;

    INSERT INTO public.user_settings (user_id)
    VALUES (NEW.id)
    ON CONFLICT (user_id) DO NOTHING;

    RETURN NEW;
END;
$$;

CREATE TRIGGER on_auth_user_created
AFTER INSERT ON auth.users
FOR EACH ROW EXECUTE FUNCTION public.handle_new_user();
~~~

The generated username is temporary.

The user must complete profile setup and choose a unique username.

The trigger must be tested in Supabase before production use.

---

# 23. Row Level Security (RLS)

RLS is mandatory for Uplift.

Every user-facing table must have RLS enabled.

Never rely solely on hiding buttons in the Android application.

## 23.1 Core RLS Principles

1. Deny access by default.
2. Users can read their own private records.
3. Circle members can read only data belonging to their Circle.
4. Shared task-list members can read only lists they have joined.
5. Alarm permissions are controlled by recipients.
6. XP events cannot be inserted directly by clients.
7. Notifications are private to recipients.
8. Sensitive writes happen through trusted Edge Functions.
9. Service-role credentials are never included in the Android app.
10. Policies must be tested using multiple real authenticated accounts.

## 23.2 Enable RLS

Enable RLS for every user-facing table.

~~~sql
ALTER TABLE public.profiles ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.notification_preferences ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.circles ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.circle_members ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.circle_invites ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.devices ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.user_blocks ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_mutes ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.remote_alarm_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_quiet_windows ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_permissions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarms ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_deliveries ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_followups ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.alarm_events ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.task_lists ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.task_list_members ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tasks ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.task_assignments ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.task_comments ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.reminders ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.nudges ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.nudge_templates ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.media_assets ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.celebration_preferences ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.notifications ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.circle_activities ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.xp_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.achievement_definitions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_achievements ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.challenge_definitions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.challenge_participants ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_stats ENABLE ROW LEVEL SECURITY;

ALTER TABLE public.idempotency_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.security_audit_events ENABLE ROW LEVEL SECURITY;
~~~

## 23.3 Helper Functions for RLS

Use carefully designed helper functions to check membership.

These functions should use a fixed search path and must not accept arbitrary user identities as proof of authority.

Example:

~~~sql
CREATE OR REPLACE FUNCTION public.is_circle_member(p_circle_id UUID)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.circle_members cm
        WHERE cm.circle_id = p_circle_id
          AND cm.user_id = auth.uid()
    );
$$;


CREATE OR REPLACE FUNCTION public.is_task_list_member(p_task_list_id UUID)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = ''
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.task_list_members tlm
        WHERE tlm.task_list_id = p_task_list_id
          AND tlm.user_id = auth.uid()
    );
$$;
~~~

Security requirements:

- Carefully inspect ownership of security-definer functions.
- Use a fixed `search_path`.
- Grant execution only to required roles.
- Never trust a client-supplied user ID.
- Review functions for privilege escalation before production deployment.

Additional helpers may be required for shared Circle profile visibility and list ownership.

## 23.4 Profile Policies

Users can access their own profile.

Other users can see only the profile information allowed by the product's relationship rules.

Example:

~~~sql
CREATE POLICY "users_read_own_profile"
ON public.profiles
FOR SELECT
TO authenticated
USING (id = auth.uid());


CREATE POLICY "users_update_own_profile"
ON public.profiles
FOR UPDATE
TO authenticated
USING (id = auth.uid())
WITH CHECK (id = auth.uid());
~~~

If Circle members need to view one another's names and avatars, implement a reviewed relationship-based read policy.

Do not enable unrestricted public profile discovery.

## 23.5 User Settings Policies

~~~sql
CREATE POLICY "users_read_own_settings"
ON public.user_settings
FOR SELECT
TO authenticated
USING (user_id = auth.uid());

CREATE POLICY "users_update_own_settings"
ON public.user_settings
FOR UPDATE
TO authenticated
USING (user_id = auth.uid())
WITH CHECK (user_id = auth.uid());
~~~

## 23.6 Circle Policies

~~~sql
CREATE POLICY "circle_members_read_circle"
ON public.circles
FOR SELECT
TO authenticated
USING (public.is_circle_member(id));


CREATE POLICY "members_read_membership"
ON public.circle_members
FOR SELECT
TO authenticated
USING (public.is_circle_member(circle_id));
~~~

Circle creation, invitation acceptance, role updates, membership changes, and deletion should go through validated backend operations.

Do not allow ordinary clients to insert arbitrary owner or admin memberships.

## 23.7 Device Policies

Users can manage their own registered devices.

~~~sql
CREATE POLICY "users_read_own_devices"
ON public.devices
FOR SELECT
TO authenticated
USING (user_id = auth.uid());

CREATE POLICY "users_manage_own_devices"
ON public.devices
FOR ALL
TO authenticated
USING (user_id = auth.uid())
WITH CHECK (user_id = auth.uid());
~~~

Device FCM tokens must never be readable by other users.

For stricter deployment, use Edge Functions for registration and token refresh rather than granting direct write access.

## 23.8 Alarm Policies

Alarm information is accessible only to the sender and recipient.

~~~sql
CREATE POLICY "alarm_participants_read"
ON public.alarms
FOR SELECT
TO authenticated
USING (
    requested_by_user_id = auth.uid()
    OR recipient_user_id = auth.uid()
);
~~~

Do not grant clients unrestricted alarm insertion or state updates.

Remote alarm creation, scheduling confirmation, cancellation, and event logging must go through Edge Functions or tightly controlled database RPCs.

Recipient-only settings:

~~~sql
CREATE POLICY "recipient_reads_remote_alarm_settings"
ON public.remote_alarm_settings
FOR SELECT
TO authenticated
USING (user_id = auth.uid());
~~~

Alarm permissions should be visible to their recipient.

A sender should receive only the minimum eligibility result needed to understand whether they can create a request.

Do not expose the recipient's complete Sleep Shield configuration to senders.

## 23.9 Task Policies

Personal lists are readable only by their owner.

Shared lists are readable only by authorised task-list members.

Example:

~~~sql
CREATE POLICY "task_list_members_read_lists"
ON public.task_lists
FOR SELECT
TO authenticated
USING (
    owner_user_id = auth.uid()
    OR public.is_task_list_member(id)
);
~~~

Tasks must inherit access from their parent list.

Example:

~~~sql
CREATE POLICY "task_list_members_read_tasks"
ON public.tasks
FOR SELECT
TO authenticated
USING (
    EXISTS (
        SELECT 1
        FROM public.task_lists tl
        WHERE tl.id = tasks.task_list_id
          AND (
              tl.owner_user_id = auth.uid()
              OR public.is_task_list_member(tl.id)
          )
    )
);
~~~

For the MVP, use backend functions for task completion, assignment, and other operations that can award XP or change permissions.

## 23.10 Nudge Policies

~~~sql
CREATE POLICY "nudge_participants_read"
ON public.nudges
FOR SELECT
TO authenticated
USING (
    sender_user_id = auth.uid()
    OR recipient_user_id = auth.uid()
);
~~~

Sending and responding should use backend functions so that blocking, mute preferences, relationship checks, and rate limits are applied consistently.

## 23.11 Notification Policies

~~~sql
CREATE POLICY "users_read_own_notifications"
ON public.notifications
FOR SELECT
TO authenticated
USING (recipient_user_id = auth.uid());

CREATE POLICY "users_update_own_notifications"
ON public.notifications
FOR UPDATE
TO authenticated
USING (recipient_user_id = auth.uid())
WITH CHECK (recipient_user_id = auth.uid());
~~~

Restrict updates to read-related columns in the database grants.

Only backend functions should create or delete notification records.

## 23.12 XP Policies

~~~sql
CREATE POLICY "users_read_own_xp"
ON public.xp_events
FOR SELECT
TO authenticated
USING (user_id = auth.uid());
~~~

Additional read access for Circle leaderboard calculations should be implemented through controlled queries or server functions.

No direct client INSERT, UPDATE, or DELETE permissions should be granted on XP events.

## 23.13 Achievement Policies

Users can read achievement definitions.

Users can read their own achievement progress.

~~~sql
CREATE POLICY "authenticated_read_achievement_definitions"
ON public.achievement_definitions
FOR SELECT
TO authenticated
USING (active = TRUE);

CREATE POLICY "users_read_own_achievements"
ON public.user_achievements
FOR SELECT
TO authenticated
USING (user_id = auth.uid());
~~~

Achievement progress and unlocks are backend-controlled.

## 23.14 Notifications, Activity, and Challenge Access

Additional RLS rules must enforce:

- Circle activity is visible only to Circle members.
- Challenge definitions are visible only when global or when the user belongs to the associated Circle.
- Challenge participation is limited to the relevant user and authorised Circle visibility.
- Daily stats are private to their owner.
- Security audit events are not exposed to normal clients.
- Idempotency records are not directly accessible to normal clients.

Do not deploy tables with RLS enabled but accidental unrestricted grants.

---

# 24. Authentication and Session Handling

## 24.1 Supabase Auth Configuration

Recommended MVP authentication:

- Email and password.
- Email verification according to launch policy.
- Password reset by email.
- Secure session refresh.
- Logout.
- Account deletion.

Avoid SMS authentication initially because it introduces additional service costs.

## 24.2 Session Lifecycle

### Registration

1. User enters email and password.
2. Supabase Auth creates account.
3. Profile trigger creates the application profile.
4. Verification email is sent if configured.
5. User completes profile setup.

### Login

1. User submits credentials.
2. Supabase Auth validates them.
3. Access token and refresh token are returned.
4. Android client securely persists the session.
5. Authenticated database/API requests begin.

### Refresh

- Use Supabase client refresh handling.
- Do not implement token renewal manually unless required by the client library.
- Handle refresh failure and revoked sessions.

### Logout

1. Revoke/log out of the Supabase session.
2. Clear locally cached user-specific information.
3. Remove or revoke the device push registration as appropriate.
4. Return to Welcome/Login.

### Account deletion

1. Require appropriate authentication.
2. Revoke sessions and device access.
3. Disable remote alarm permissions.
4. Invalidate pending alarm requests.
5. Resolve Circle ownership.
6. Resolve shared task-list ownership.
7. Remove or anonymise user data according to the deletion policy.
8. Delete the Supabase Auth account after dependent records are handled.

---

# 25. Data Ownership Rules

Data ownership must be explicit.

| Data | Owner | Other users' access |
|---|---|---|
| Profile | Individual user | Limited relationship-based profile visibility |
| User settings | Individual user | No access |
| Personal tasks | Individual user | No access |
| Shared task list | List owner | Explicit members only |
| Shared tasks | Parent list access rules | List members only |
| Circle | Circle owner | Circle members only |
| Circle membership | Circle relationship | Circle members and authorised admins |
| Circle invite | Circle owner/admin | Only valid token holders can join |
| Device | Device owner | No access to other users' tokens |
| Remote alarm permission | Recipient | Sender sees only limited eligibility |
| Personal alarm | Recipient | Recipient only |
| Remote alarm | Sender and recipient | Other Circle members do not automatically see it |
| Alarm event details | Alarm participants | Restricted |
| Nudge | Sender/recipient | Only participants |
| Celebration local media | Device owner | No server access |
| Uploaded private media | Uploading user | Owner only |
| Circle-shared media | User/Circle relationship | Authorised Circle members |
| XP events | User earning XP | Controlled Circle ranking access |
| Achievement progress | Individual user | Limited public/shared presentation |
| Notifications | Notification recipient | Recipient only |
| Circle activity | Circle | Current members, subject to event visibility |
| Security audit logs | Platform/backend | Restricted operations access |

## 25.1 Important Privacy Rules

- Joining a Circle does not expose personal tasks.
- Joining a Circle does not automatically grant remote alarm permissions.
- A remote alarm sender cannot read recipient-private settings.
- Personal celebration media remains local unless explicitly uploaded.
- A user can revoke remote alarm permissions.
- Leaving a Circle removes access to future Circle content.
- No user can modify another user's profile, tasks, reminders, or settings.
- Client-provided user IDs must never be treated as proof of ownership.

---

# 26. Backend API Responsibilities

Sensitive operations should be implemented through Supabase Edge Functions.

Recommended functions:

| Function | Responsibility |
|---|---|
| `create-circle` | Create Circle and owner membership transactionally |
| `create-circle-invite` | Create invitation |
| `accept-circle-invite` | Validate and accept invitation |
| `remove-circle-member` | Remove authorised member |
| `update-circle-role` | Change admin/member role |
| `register-device` | Register/refresh FCM token |
| `request-remote-alarm` | Validate and create remote alarm |
| `process-alarm-delivery` | Dispatch request through FCM |
| `confirm-alarm-scheduled` | Record recipient-device confirmation |
| `report-alarm-failure` | Record local scheduling failure |
| `cancel-alarm` | Process cancellation |
| `revoke-alarm-permission` | Revoke permission and invalidate pending requests |
| `send-nudge` | Validate and send a nudge |
| `respond-to-nudge` | Record Done/Later response |
| `create-task` | Validate and create task |
| `complete-task` | Complete task and create eligible XP event |
| `assign-task` | Validate task assignment |
| `award-xp` | Internal trusted reward processing |
| `get-circle-leaderboard` | Return authorised leaderboard data |
| `update-celebration-preference` | Update celebration selection |
| `delete-account` | Safely process account deletion |

The function names are proposed API names.

They are not deployed endpoints until implemented.

---

# 27. Critical Backend Processing Rules

## 27.1 Remote Alarm Request Processing

When a sender requests a remote alarm:

1. Authenticate the sender.
2. Load recipient identity.
3. Confirm recipient remote alarms are enabled.
4. Confirm a valid recipient-to-sender permission exists.
5. Check that neither user has blocked the other.
6. Confirm required relationship/Circle rules.
7. Enforce global daily limit.
8. Enforce per-contact daily limit.
9. Enforce minimum interval.
10. Check quiet windows.
11. Validate scheduling horizon.
12. Validate recurrence permissions.
13. Validate time and timezone.
14. Check the idempotency key.
15. Create the alarm record.
16. Select the recipient's registered primary alarm device.
17. Create a delivery record.
18. Dispatch through FCM.
19. Return `pending_device`.

**Do not return Scheduled at this point.**

## 27.2 Recipient Device Scheduling

When the recipient device receives the alarm request:

1. Validate request ID.
2. Check expiry.
3. Check current recipient permissions.
4. Check current sender permission.
5. Check local exact-alarm capability.
6. Check for an existing local alarm with the same ID.
7. Schedule with AlarmManager.
8. Persist local alarm state in Room.
9. Report local scheduling confirmation.
10. Backend updates the alarm to Scheduled.

FCM is not the alarm timer.

AlarmManager is responsible for the local scheduled alarm.

## 27.3 Alarm Cancellation

- Cancellation must be checked against current permissions.
- Sender and recipient may have different cancellation authority.
- Sender cancellation must not be allowed after product-defined restrictions.
- Recipient must always retain control.
- Backend records `cancel_requested`.
- Recipient device cancels the local AlarmManager entry.
- Device reports cancellation confirmation.
- Backend records `cancelled`.
- If the device is offline, do not falsely claim that cancellation has completed.

## 27.4 Wake-Up Confirmation

When a user confirms waking up:

1. Validate the alarm and recipient.
2. Check that the alarm was triggered.
3. Verify the configured confirmation action.
4. Record confirmation time.
5. Mark alarm completed.
6. Cancel pending follow-up.
7. Generate eligible XP event once.
8. Update derived statistics.
9. Generate permitted notification/activity records.
10. Return confirmed status.

The maths challenge must never prevent a user from stopping the ringing alarm.

## 27.5 XP Awarding

XP must be awarded through trusted backend logic.

Example initial rules:

| Event | Proposed XP |
|---|---:|
| Confirmed on-time wake-up | +20 |
| Personal task completed | +10 |
| Assigned shared task completed | +15 |
| Daily water goal | +10 |
| Verified study session | +20 |
| Daily goals bonus | +25 |

These amounts are starting suggestions and must be finalised before production.

Rules:

- One eligible event can generate only one XP award.
- Duplicate requests must return the existing result.
- Client cannot submit arbitrary point values.
- Repetitive activities must have caps.
- Alarm dismissal alone is not a rewarded event.
- Use `xp_events` as the source of truth.

---

# 28. Leaderboard Query Design

Daily and weekly Circle leaderboards should be calculated from trusted XP records.

For a selected Circle:

1. Verify the requesting user is a current member.
2. Load current Circle members.
3. Sum eligible **Circle-attributed** XP events (`circle_id = p_circle_id`) in the requested period. Personal tasks and personal wake-ups (`circle_id IS NULL`) contribute to personal XP, not automatically to Circle leaderboards.
4. Group by user.
5. Sort by points.
6. Apply deterministic tie handling.
7. Return only the fields required by the UI.

Suggested returned fields:

- user_id
- display_name
- avatar_path
- period_xp
- rank
- current_user_indicator

Do not return private task titles, full alarm history, or other users' private activity.

For the MVP, calculate rankings with SQL queries.

If usage increases, introduce precomputed leaderboard aggregates only after measuring real query performance.

---

# 29. Supabase Storage Design

Recommended buckets:

| Bucket | Purpose | Access |
|---|---|---|
| `profile-avatars` | User avatars | Controlled |
| `circle-images` | Circle images | Circle access |
| `celebration-media` | Uploaded celebration assets | Private/user/Circle |
| `built-in-media` | Curated built-in content | Read-only catalogue |

Rules:

- Use private buckets for private user media.
- Generate signed URLs when access is authorised.
- Apply ownership checks.
- Check media type and file size.
- Never store raw media blobs in PostgreSQL.
- Remove orphaned media when records are deleted.
- Do not allow arbitrary uploads into built-in media.
- Keep user-selected local media local unless sharing is explicitly enabled.

---

# 30. Security Requirements

## 30.1 Secret Management

Never embed these in the Android application:

- Supabase service-role key.
- FCM server credentials.
- Database password.
- Privileged Edge Function secrets.
- Private signing credentials.

Store privileged values in server-side secret configuration.

The Android application should contain only the public Supabase project URL and appropriate public client key.

## 30.2 API Security

- Require authentication for protected operations.
- Validate JWTs server-side.
- Derive acting user ID from the authenticated session.
- Validate all inputs.
- Use rate limiting.
- Use idempotency keys.
- Reject unknown or unsupported status transitions.
- Do not expose stack traces.
- Do not return SQL error details.
- Avoid leaking whether private records exist.

## 30.3 Database Security

- Enable RLS on user-facing tables.
- Use least-privilege grants.
- Restrict privileged functions.
- Audit sensitive operations.
- Use foreign keys and constraints.
- Protect user-owned rows.
- Review storage policies as carefully as database policies.

## 30.4 Remote Alarm Abuse Prevention

Implement:

- Recipient pre-authorisation.
- Global alarm limits.
- Per-contact limits.
- Minimum scheduling intervals.
- Protected quiet windows.
- Scheduling horizon restrictions.
- Expiring requests.
- Request deduplication.
- Replay protection.
- Permission revocation.
- Blocking.
- Rate limiting.
- Audit events.

Backend enforcement is mandatory.

Frontend protection alone is insufficient.

## 30.5 XP Abuse Prevention

- Do not accept XP values from the client.
- Validate task completion.
- Validate wake-up confirmation.
- Use unique reward event keys.
- Apply repeat-event caps.
- Restrict XP table writes.
- Audit corrections and manual adjustments.

## 30.6 Media Security

- Validate MIME type and actual file content.
- Apply file size limits.
- Validate video/audio duration.
- Prevent cross-user storage access.
- Use signed URLs for private media.
- Check Circle membership for Circle-shared assets.
- Delete or quarantine invalid uploads.

## 30.7 Security Testing

Before private beta, test:

1. Unauthenticated database requests.
2. User A reading User B's private tasks.
3. Non-member reading Circle information.
4. Removed member accessing old Circle records.
5. Unauthorized alarm requests.
6. Revoked alarm permission.
7. Replayed alarm requests.
8. Duplicate XP awards.
9. Forged user IDs.
10. Expired invite links.
11. FCM token access by another user.
12. Private media access by another user.
13. Direct client updates to alarm status.
14. Direct client insertion of XP events.
15. Account deletion with Circle ownership dependencies.

---

# 31. Data Deletion and Retention

Account deletion must be treated as a controlled backend workflow.

## 31.1 Account Deletion Process

Before deleting `auth.users`:

1. Verify the user.
2. Revoke active sessions.
3. Disable registered device push tokens.
4. Revoke remote alarm permissions.
5. Cancel or invalidate pending alarm requests.
6. Resolve Circle ownership.
7. Resolve shared task-list ownership.
8. Remove personal data or anonymise it according to policy.
9. Remove private uploaded media or transfer ownership only when legally and product-wise justified.
10. Delete the Auth account.
11. Verify dependent data cleanup.

## 31.2 Circle Ownership

The owner of a Circle cannot simply disappear while leaving an ownerless Circle.

Before account deletion:

- Transfer ownership to another member, or
- Delete the Circle according to the product's policy.

Ownership transfer must be transactional.

## 31.3 Shared Task Lists

Before deleting a task-list owner:

- Transfer ownership to another authorised list member, or
- Delete the list according to the retention policy.

Do not silently leave shared records without an owner.

## 31.4 Data Retention

Define explicit retention periods for:

- Alarm event history.
- Notification history.
- Security audit events.
- Expired invitations.
- Idempotency keys.
- Deleted media.
- Account deletion records.

These retention periods must be documented in the privacy policy and implemented in scheduled cleanup jobs.

Do not retain personal data indefinitely without a reason.

---

# 32. Performance and Query Optimisation

## 32.1 Database Query Requirements

- Use indexes for common filters and joins.
- Avoid loading all historical alarm events on every screen.
- Paginate Circle activity.
- Paginate notifications.
- Paginate XP history.
- Use appropriate date ranges for leaderboard queries.
- Select only the columns needed by the client.
- Avoid N+1 queries.
- Use database-side aggregation for leaderboard calculations.
- Keep large media files in Storage.

## 32.2 Recommended Pagination

Use cursor-based pagination for:

- Circle activities.
- Notifications.
- XP history.
- Alarm history.
- Task comments.

Use a stable ordering such as:

`created_at DESC, id DESC`

Do not rely on offset pagination for rapidly changing activity streams at scale.

## 32.3 Monitoring

Monitor:

- Database query latency.
- Slow queries.
- Edge Function failures.
- FCM delivery failures.
- Alarm scheduling confirmation rates.
- Database size.
- Storage use.
- User growth.
- API error rates.

---

# 33. Backup and Migration Strategy

## 33.1 Database Migrations

- Keep SQL migrations in GitHub.
- Give every migration a unique timestamp/version.
- Never rely on undocumented manual dashboard changes.
- Test migrations on development before production.
- Do not edit historical migrations after they have been applied in shared environments.
- Use forward migrations and controlled rollbacks where possible.

## 33.2 Backups

- Understand the backup and recovery capability of the selected Supabase plan.
- Export important configuration and database data as appropriate.
- Keep built-in media assets backed up separately.
- Test restoration procedures rather than assuming backups work.

## 33.3 Environment Separation

Use separate environments where practical:

**Development**
- Test users.
- Sample Circles.
- Test alarms.
- Development FCM configuration.

**Production**
- Real accounts.
- Restricted secrets.
- Production RLS.
- Production FCM.
- Monitoring and backup policies.

Do not use production data casually in development.

---

# 34. Recommended Implementation Order

Build the backend incrementally.

## Phase 1 — Database Foundation

- Configure Supabase project.
- Create profiles.
- Configure automatic profile creation.
- Create user settings.
- Implement authentication.
- Add baseline RLS.

## Phase 2 — Circles

- Create Circles.
- Add membership.
- Create invitation system.
- Validate member permissions.
- Add Circle RLS tests.

## Phase 3 — Device and Alarm Foundation

- Register devices.
- Store FCM tokens.
- Create alarm settings.
- Create alarm permissions.
- Implement Sleep Shield.
- Create alarm records.
- Implement remote alarm request flow.
- Implement device scheduling confirmation.
- Implement cancellation and event history.

## Phase 4 — Productivity

- Create task lists.
- Implement task-list membership.
- Add tasks and assignments.
- Add reminders.
- Add nudges.

## Phase 5 — Celebrations

- Create media metadata.
- Configure Storage policies.
- Add celebration preferences.
- Support global and Circle-specific preferences.

## Phase 6 — Gamification

- Add XP ledger.
- Implement trusted reward functions.
- Add achievements.
- Add challenges.
- Implement Circle leaderboards.
- Add daily aggregate statistics if needed.

## Phase 7 — Hardening

- Test all RLS policies.
- Test abuse prevention.
- Test duplicate requests.
- Test deletion workflows.
- Add monitoring.
- Review data retention.
- Validate production configuration.

---

# 35. Backend Acceptance Criteria

The backend MVP is ready for private beta when:

## Authentication

- Users can register and log in.
- Profiles are created automatically.
- Sessions refresh correctly.
- Logout clears local account state.
- Account deletion is implemented safely.

## Circles

- Users can create Circles.
- Users can invite members.
- Invitations expire and enforce usage limits.
- Roles are enforced.
- Non-members cannot read Circle data.

## Devices

- Devices can be registered.
- FCM tokens can be refreshed.
- Invalid devices can be revoked.
- Each user has a valid primary alarm device when required.

## Alarms

- Recipient can grant/revoke permissions.
- Backend enforces Sleep Shield.
- Remote requests cannot bypass limits.
- FCM dispatch is recorded separately from local scheduling.
- Recipient device can confirm scheduling.
- Duplicate requests do not create duplicate alarms.
- Cancellation states are accurate.
- Wake-up confirmation produces one eligible XP event.
- Follow-up alarms follow recipient preferences.

## Tasks

- Personal lists remain private.
- Shared lists enforce explicit membership.
- Assignments validate membership.
- Task completion is idempotent.
- XP is not client-forgeable.

## Nudges

- Sender/recipient access is restricted.
- Blocks and rate limits are enforced.
- Done/Later responses work.
- Scheduled reminders use recipient preferences.

## Celebrations

- Built-in media can be selected.
- Local media can remain device-local.
- Shared media requires explicit upload.
- Circle-specific preferences are supported.
- Private media is not publicly accessible.

## Gamification

- XP events are backend-generated.
- Achievements are validated.
- Challenges enforce participation and completion rules.
- Leaderboards are correctly scoped to Circles.

## Security

- All user-facing tables have RLS.
- No privileged keys are exposed in the app.
- Cross-user access tests pass.
- Storage policies are tested.
- Security-sensitive changes are audited.

---

# 36. Important Technical Decisions

| Decision | Selected Approach | Reason |
|---|---|---|
| Primary database | PostgreSQL | Relational relationships and transactions |
| Authentication | Supabase Auth | Managed authentication and sessions |
| User profile storage | `public.profiles` | Separates app profile from managed auth data |
| Backend logic | Edge Functions | Keeps sensitive operations server-side |
| Database access | RLS | Enforces row-level ownership and permissions |
| Main identifiers | UUID | Stable distributed identifiers |
| Timestamp storage | TIMESTAMPTZ | Correct absolute time representation |
| Media storage | Supabase Storage | Avoids storing binary media in PostgreSQL |
| Alarm execution | Local Android AlarmManager | Does not depend on push arrival time |
| Push delivery | FCM | Delivers requests and notifications |
| Alarm state tracking | alarms + deliveries + events | Separates request, delivery, and local scheduling |
| XP system | Immutable XP event ledger | Prevents arbitrary score editing |
| Shared task security | Explicit task-list membership | Circle membership must not expose every task |
| Local celebration media | Room | Keeps private gallery content on device |
| Backend architecture | Modular managed backend | Lower MVP complexity |

---

# 37. Open Technical Decisions

The following values must be finalised before their relevant features enter production.

1. Minimum and maximum remote alarm scheduling horizon.
2. Default global daily remote alarm limit.
3. Per-contact alarm limit.
4. Minimum interval between remote alarms.
5. Default quiet hours.
6. Follow-up alarm delay options.
7. Remote alarm request expiry.
8. Maximum media upload size.
9. Maximum video/audio duration.
10. XP values and anti-abuse thresholds.
11. Challenge definitions and reward rules.
12. Alarm event retention period.
13. Notification retention period.
14. Circle ownership transfer policy: RESOLVED — see Approved Stage 4 Decisions & Migration 002 Checklist below.
15. Shared task-list ownership transfer policy.
16. Account deletion retention rules.
17. Whether multiple devices may receive alarm delivery or only one primary device.
18. Whether task comments are included in the first release.

These values must live in central configuration or database settings rather than being scattered as arbitrary constants throughout the application.

### Approved Provisional Development Defaults & Stage 3 Migration Checklist

**Provisional server-side defaults (mirrored in Android `AppConfig`):**
- Global incoming remote alarms per day: `3`
- Minimum interval between remote alarms: `30 minutes`
- Maximum scheduling horizon: `7 days`
- Minimum remote alarm lead time: `5 minutes`
- Wake-up confirmation window: `15 minutes`
- Celebration media upload max size: `15 MB`
- Video duration max: `15 seconds`
- Basic text comments on shared tasks: **included in Version 1** (attachments/advanced discussion deferred)
- **Alarm request expiry policy:** Standard horizon (`leadTime >= 45 min`): `min(now + 24h, scheduled_at - 30 min)`. Short horizon (`5 min <= leadTime < 45 min`): `min(now + 15 min, scheduled_at - 2 min)`.

**Required fixes/additions when writing Stage 3 SQL migrations (do not apply §19 verbatim without these):**
1. Add `profiles.onboarding_completed_at TIMESTAMPTZ` for S-007/S-008 routing.
2. Add `circle_members.share_wakeup_status BOOLEAN NOT NULL DEFAULT FALSE` for S-091 opt-in wake-up sharing.
3. Add `reminders.task_id UUID REFERENCES public.tasks(id) ON DELETE CASCADE` for optional task reminders.
4. Remove the duplicate `profiles_username_lower_unique` index definition in §20.
5. Soft-revoke devices (`devices.revoked_at`) instead of hard-deleting rows referenced by `alarms.scheduled_device_id` (avoids violating the `status = 'scheduled'` `CHECK` constraint).
6. Handle `ON DELETE` FKs cleanly in `delete-account` (`circle_invites`, `alarms`, `alarm_followups`, `tasks`, `task_assignments`, `task_comments`, `nudges`).
7. Extend `handle_new_user()` to also seed `remote_alarm_settings` and a default personal `task_lists` row (`scope = 'personal'`).
8. Add `set_updated_at()` triggers to all remaining tables containing `updated_at` and validate `alarm_quiet_windows.days_of_week`.
9. Author **complete RLS policies** across all user-facing tables (including scoped Circle-member profile reads) + column-restricted `UPDATE (read_at)` grant on `notifications` + `register-device`-only writes on `devices` + minimal sender eligibility RPC for remote alarms.
10. Keep `award-xp` and `process-alarm-delivery` **internal-only** (never client-callable HTTP Edge Functions).
11. Add PostgreSQL-backed `rate_limit_buckets` table and atomic rate-limit RPC (no Redis required for MVP).

### Approved Stage 4 Decisions & Migration 002 Checklist

**Approved Stage 4 decisions:**
1. **Invitations:** Link/code invitations only (`token_hash` = SHA-256 of 128-bit high-entropy token; never store raw tokens server-side). Validated preview returns only `{ circle_name, member_count, expires_at, already_member }` after active/unexpired/unblocked checks, with explicit **Accept & Join** and **Decline** (decline does not consume a use). No direct username invitations.
2. **Role permissions matrix:**
   - **Owner** (strictly 1 per Circle): Edit Circle, upload/remove Circle image, create/revoke invites, promote `member -> admin`, demote `admin -> member`, remove `admin` or `member`, transfer ownership, delete Circle.
   - **Admin:** Edit Circle name/description/image, create/revoke invites, remove `member`s only. Cannot promote/demote, remove another `admin`, transfer ownership, or delete Circle.
   - **Member:** View Circle, members, safe co-member profiles, and Circle activity; mute/block members; leave Circle.
3. **Ownership & account deletion:** An owner with other members must transfer ownership before leaving (`OWNER_TRANSFER_REQUIRED`). A sole remaining owner must delete the Circle directly. Future `delete-account` requires explicit user resolution of every owned Circle (transfer or delete first; no silent automatic reassignment).
4. **Co-member profile visibility:** Keep `public.profiles` RLS strictly self-only (`id = (SELECT auth.uid())`). Expose co-member profiles exclusively through a reviewed `SECURITY DEFINER` RPC `public.get_circle_members_with_profiles(p_circle_id UUID)` that enforces `is_circle_member(p_circle_id)` and returns only `{ user_id, role, joined_at, username, display_name, bio, avatar_path }`. Never expose `onboarding_completed_at` or future private columns.
5. **Circle images:** Include the private `circle-images` Storage bucket (`5 MiB`, `image/jpeg`, `image/png`, `image/webp`; zero direct client writes), the `upload-circle-image` Edge Function (owner/admin only, magic-byte validation, old-object cleanup), and Android Photo Picker integration in Stage 4.
6. **Provisional Circle limits & presets (centralized in `AppConfig`, mirrored server-side):**
   - Circle name: `2–60` trimmed chars; description: `0–240` chars.
   - Max Circles per user: `20` memberships (`10` owned).
   - Max members per Circle: `25`.
   - Max active invite links per Circle: `5`.
   - Invite expiry presets: `24 hours`, `7 days` (default), `30 days`.
   - Invite `max_uses` presets: `1`, `5`, `10` (default), `25`.
   - Circle image max upload size: `5 MiB` (JPEG/PNG/WebP).

**Additional Stage 4 security & consistency requirements (Migration 002 & Android):**
- **Requirement A — Single-owner database invariant:** In addition to the partial unique index `circle_members_one_owner_idx ON public.circle_members (circle_id) WHERE role = 'owner'`, add `DEFERRABLE INITIALLY DEFERRED` constraint triggers on both `public.circles` (`AFTER INSERT OR UPDATE OF owner_user_id`) and `public.circle_members` (`AFTER INSERT OR UPDATE OF role, user_id, circle_id OR DELETE`) asserting at transaction commit that for every existing Circle there is exactly one `circle_members` row with `role = 'owner'` and its `user_id` equals `circles.owner_user_id` (skipping cleanly when the parent `circles` row was deleted in the same transaction). Paired with transactional RPCs (`create_circle_tx`, `transfer_circle_ownership_tx`, `remove_or_leave_circle_tx`, `delete_circle_tx`).
- **Requirement B — Realtime as untrusted invalidation hints:** Treat Supabase Realtime events solely as triggers to re-query authoritative backend state under RLS — never as the source of truth for authorization or membership. Reconcile against the backend on WebSocket reconnect and app foreground resume (`ON_START`). Perform set-difference purges against local Room Circle caches so removed/deleted Circles are purged immediately even if a `DELETE` event is missed. Disconnect all channels in `AccountTransitionBarrier`.
- **Requirement C — Process-death-safe invite deep links:** Use a short-lived Tink-encrypted `EncryptedPendingInviteStore` (separate `uplift_pending_invite` key with distinct AAD in `uplift_secure_auth` DataStore, 30-min TTL, `capturedWhileAuthenticatedUserId` isolation) to survive Android process death during login/email verification, plus a clean reopen-link fallback if expired or reset. Keep `JoinCircleRoute` parameterless so raw invite tokens never enter Navigation args, `SavedStateHandle`, Bundle state, Room, or logs.

---

# 38. Final Backend Architecture Recommendation

Build Uplift using:

- Supabase Auth for user authentication.
- PostgreSQL for relational application data.
- Supabase Edge Functions for sensitive business logic.
- Supabase Storage for uploaded media.
- Firebase Cloud Messaging for push delivery.
- Android Room and AlarmManager for local alarm persistence and execution.

The most important architectural requirement is the separation of:

1. **Remote alarm request creation.**
2. **Push notification delivery.**
3. **Recipient-device scheduling confirmation.**
4. **Actual local alarm execution.**
5. **Wake-up confirmation.**

These are separate events and must have separate records and statuses.

Similarly, keep:

- Circle membership separate from alarm authorisation.
- Personal tasks separate from shared task access.
- Local celebration media separate from uploaded media.
- XP events separate from client-visible progress values.

This structure provides a manageable starting point for the Uplift MVP without introducing unnecessary infrastructure.

**Primary backend priority:** Protect user ownership, enforce permissions on the server, and make the remote alarm system reliable and auditable.

**Product Vision: Grow together. Get things done.**
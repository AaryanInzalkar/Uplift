# Uplift --- Technical Requirements Document (TRD)

**Version:** 1.0\
**Related document:** Uplift Product Requirements Document (PRD) v1.0\
**Platform:** Android first\
**Status:** Proposed technical baseline\
**Primary objective:** Define the technical architecture, technology
stack, data model, APIs, security controls, and deployment approach
required to build the Uplift MVP.

------------------------------------------------------------------------

## 1. Purpose and Scope

This Technical Requirements Document translates the Uplift PRD into an
implementable technical design.

Uplift is a social productivity application built around private groups
called **Circles**. Its core capabilities include remote/shared alarms,
wake-up confirmation, personalised celebrations, tasks, nudges,
reminders, and Circle-based gamification.

This document defines:

-   Android frontend stack and application architecture.
-   Backend services and server-side responsibilities.
-   Database and data model.
-   Authentication and authorisation.
-   API conventions and key endpoints.
-   Remote alarm delivery and local scheduling architecture.
-   Security, privacy, reliability, and abuse-prevention requirements.
-   Development, testing, and deployment strategy.
-   Technical decisions and their rationale.

This is an MVP architecture. It intentionally avoids premature
infrastructure complexity.

------------------------------------------------------------------------

## 2. Architecture Overview

### 2.1 High-Level Architecture

Uplift will use a native Android application connected to a managed
backend.

**Main components:**

1.  **Android application:** User interface, local data, alarm
    scheduling, media playback, and device permissions.
2.  **Supabase:** Authentication, PostgreSQL database, object storage,
    realtime capabilities where needed, and Edge Functions.
3.  **Firebase Cloud Messaging (FCM):** Push notification delivery to
    Android devices.
4.  **Android operating system:** Local alarm execution through
    AlarmManager and event handling through BroadcastReceiver.

### 2.2 High-Level System Diagram

``` mermaid
flowchart TD
    A[Uplift Android App] --> B[Supabase Auth]
    A --> C[Supabase Edge Functions]
    A <--> D[(Supabase PostgreSQL)]
    A <--> E[Supabase Storage]
    C --> D
    C --> F[Firebase Cloud Messaging]
    F --> G[Recipient Android Device]
    G --> H[Request Validation]
    H --> I[Local AlarmManager]
    I --> J[Alarm Receiver / Alarm UI]
    J --> K[Wake-up Confirmation]
    K --> C
    C --> D
    G --> L[Local Room Database]
```

### 2.3 Architectural Principles

-   Keep alarm execution on the recipient's Android device.
-   Treat the backend as the authority for identity, permissions,
    request validation, and shared state.
-   Treat the receiving device as the authority for whether an alarm was
    actually scheduled locally.
-   Use server-side validation for all sensitive operations.
-   Keep personal data private by default.
-   Build a modular monolith rather than multiple microservices.
-   Persist critical alarm state locally so the app can recover from
    process restarts and device reboots where Android permits.
-   Use asynchronous push delivery only to communicate a request, never
    as the actual alarm clock.

------------------------------------------------------------------------

## 3. Frontend Technology Stack

### 3.1 Primary Stack

  -----------------------------------------------------------------------
  Component               Technology              Responsibility
  ----------------------- ----------------------- -----------------------
  Language                Kotlin                  Main Android
                                                  application language

  UI framework            Jetpack Compose         Declarative user
                                                  interface

  IDE                     Android Studio          Development, emulator,
                                                  debugging, builds

  Architecture            MVVM with repository    Separation of UI,
                          pattern                 state, and data

  Dependency injection    Hilt                    Dependency management

  Async operations        Kotlin Coroutines and   Background work and
                          Flow                    reactive state

  Navigation              Navigation Compose      Screen navigation

  Local database          Room                    Local persistence and
                                                  alarm records

  Preferences             DataStore               Small settings and user
                                                  preferences

  Networking              Supabase Kotlin client  Backend communication
                          or a controlled HTTP    
                          client                  

  Media playback          Android Media3          In-app audio/video
                                                  playback

  Media selection         Android Photo Picker    User-selected gallery
                                                  media

  Push notifications      Firebase Cloud          Incoming remote events
                          Messaging               

  Alarm scheduling        AlarmManager            Local alarm execution

  Background work         WorkManager             Deferrable work, sync,
                                                  cleanup

  Image loading           Coil                    Image rendering and
                                                  caching
  -----------------------------------------------------------------------

Library versions should be pinned and updated deliberately. Avoid
adopting alpha or experimental libraries for critical alarm
functionality unless there is a clear need.

### 3.2 Application Architecture

Use MVVM (Model-View-ViewModel) with feature-oriented modular packages.

Responsibilities:

-   **UI layer:** Compose screens and reusable components.
-   **ViewModel layer:** Screen state, user actions, and presentation
    logic.
-   **Domain layer:** Business rules and use cases.
-   **Data layer:** Repositories, API clients, local database access,
    and DTO mapping.
-   **Platform layer:** AlarmManager, notification channels, receivers,
    media, and Android permissions.

A feature should not directly access Supabase or Room from a Compose
screen. It should use a ViewModel and repository/use-case boundary.

### 3.3 Proposed Android Project Structure

``` text
Uplift/
├── app/
│   └── src/main/
│       ├── java/com/uplift/app/
│       │   ├── core/
│       │   │   ├── di/
│       │   │   ├── network/
│       │   │   ├── database/
│       │   │   ├── notifications/
│       │   │   ├── permissions/
│       │   │   └── util/
│       │   ├── data/
│       │   │   ├── remote/
│       │   │   ├── local/
│       │   │   ├── repository/
│       │   │   └── mapper/
│       │   ├── domain/
│       │   │   ├── model/
│       │   │   └── usecase/
│       │   ├── features/
│       │   │   ├── auth/
│       │   │   ├── home/
│       │   │   ├── circles/
│       │   │   ├── alarms/
│       │   │   ├── celebrations/
│       │   │   ├── tasks/
│       │   │   ├── nudges/
│       │   │   ├── leaderboard/
│       │   │   └── settings/
│       │   ├── platform/
│       │   │   ├── alarm/
│       │   │   ├── receiver/
│       │   │   └── media/
│       │   ├── navigation/
│       │   └── MainActivity.kt
│       └── AndroidManifest.xml
├── supabase/
│   ├── migrations/
│   ├── functions/
│   └── seed/
├── docs/
├── gradle/
├── README.md
└── .gitignore
```

This is a starting structure. The project should not be split into many
Gradle modules until build time, ownership, or code boundaries justify
that complexity.

### 3.4 Android Platform Requirements

-   Minimum supported Android API level: **`minSdk = 26` (Android 8.0)**, **`compileSdk = 36`**, **`targetSdk = 36`**.
-   Use **`SCHEDULE_EXACT_ALARM`** for exact scheduling. Do **not** use `USE_EXACT_ALARM` without a separate Google Play policy eligibility review.
-   Request notification permission where required by the Android
    version.
-   Handle exact-alarm access and explain why it is needed.
-   Check exact-alarm capability before scheduling.
-   Provide a clear fallback or setup path when exact alarms are
    unavailable.
-   Use explicit, non-exported receivers unless an exported component is
    strictly required.
-   Re-register eligible alarms after reboot using a post-unlock boot receiver (`BOOT_COMPLETED`; no Direct Boot DE storage mirror in Stage 5).
-   Reconcile local scheduled alarms with backend state after app launch
    and network recovery.
-   Handle time-zone, system-clock, package-replaced, and exact-alarm permission changes.
-   Enforce auto-silence via a separately scheduled, persisted `AlarmManager` timeout (`ACTION_RING_TIMEOUT` + Room `auto_silence_at_epoch_ms`), never solely via an in-memory timer.
-   Provide a 3-channel alarm notification architecture including an audible `FLAG_INSISTENT` fallback channel (`uplift_alarm_fallback_audible`) when foreground service startup or full-screen presentation is unavailable; note explicitly that `FLAG_INSISTENT` stops repeating once the notification is cancelled or its notification window/shade is opened, so opening the ringing screen immediately promotes audio to foreground playback.
-   Never assume that a push notification will arrive at the exact alarm
    time.
-   Do not request broad storage access for celebration media; use the
    **Android Photo Picker** for images, GIFs, and videos, and **`ACTION_OPEN_DOCUMENT` (`audio/*`)** for audio files, persisting access only when supported and necessary.

**Important Android limitation:** Device power-off, force-stop
behaviour, manufacturer battery restrictions, revoked permissions, and
OS scheduling policies can affect alarm delivery. The app must explain
these limitations and must not promise perfect delivery on every device.

------------------------------------------------------------------------

## 4. Backend Technology Stack

### 4.1 Selected Backend

**Supabase** is the proposed backend platform for the MVP.

  -----------------------------------------------------------------------
  Service                             Responsibility
  ----------------------------------- -----------------------------------
  Supabase Auth                       Registration, login, sessions,
                                      password recovery

  Supabase PostgreSQL                 Application data and relational
                                      records

  Supabase Edge Functions             Trusted business logic and
                                      protected operations

  Supabase Storage                    Optional shared celebration media

  Supabase Realtime                   Selected live updates where useful

  Firebase Cloud Messaging            Android push delivery
  -----------------------------------------------------------------------

### 4.2 Backend Design

Use Supabase as a managed backend with server-side Edge Functions for
sensitive workflows.

The Android app may use Supabase Auth and read permitted data through
access-controlled APIs. Operations that affect permissions, alarm
requests, XP, leaderboard results, or notification dispatch must be
validated server-side.

Do not place service-role keys, FCM server credentials, or other
privileged secrets inside the Android application.

### 4.3 Edge Function Responsibilities

Proposed Edge Functions:

-   `create-circle`
-   `invite-circle-member`
-   `accept-circle-invite`
-   `request-remote-alarm`
-   `confirm-alarm-scheduled`
-   `cancel-alarm`
-   `update-remote-alarm-permissions`
-   `send-nudge`
-   `create-shared-task`
-   `complete-task`
-   `get-circle-leaderboard`
-   `register-device-token`
-   `delete-account`

> **Approved Decision (v1.0 Alignment):** Pre-authorised remote alarms auto-schedule on the recipient's device without per-request approval (`pending_device -> scheduled`); `respond-to-alarm-request` and the `accepted` state are dropped. `award-xp` and `process-alarm-delivery` are **internal-only** server helpers/RPCs (never exposed as client-callable endpoints).

Names are illustrative and may be consolidated where that keeps the API
simpler.

### 4.4 What Must Run on the Backend

The following operations must not rely solely on client-side checks:

-   Checking whether a sender is authorised to request an alarm.
-   Enforcing Sleep Shield quotas and quiet windows.
-   Validating Circle membership and role permissions.
-   Preventing duplicate alarm requests.
-   Issuing and recording XP.
-   Calculating trusted leaderboard values.
-   Validating shared task access.
-   Sending FCM messages using protected credentials.
-   Account deletion and related data cleanup.

------------------------------------------------------------------------

## 5. Database Requirements

### 5.1 Database Technology

Use **PostgreSQL through Supabase**.

Reasons:

-   Relational data fits users, Circles, memberships, tasks, and alarm
    permissions.
-   Transactions and constraints help protect important state changes.
-   Row Level Security supports database-level access enforcement.
-   SQL makes reporting and leaderboard queries straightforward.
-   Supabase provides managed database operations for a small team.

### 5.2 Core Data Entities

  -----------------------------------------------------------------------
  Entity                              Purpose
  ----------------------------------- -----------------------------------
  profiles                            Public/basic user profile
                                      information

  circles                             Private groups

  circle_members                      User-to-Circle membership and roles

  circle_invites                      Invitation codes, status, and
                                      expiry

  devices                             Registered Android devices and push
                                      tokens

  alarm_permissions                   Recipient-approved sender
                                      permissions and limits

  alarms                              Personal and remote alarm records

  alarm_events                        State transitions and audit events

  celebration_preferences             Default and Circle-specific
                                      celebration settings

  media_assets                        Metadata for built-in or uploaded
                                      media

  tasks                               Personal and shared tasks

  task_members                        Access to shared task lists

  task_assignments                    User assignment records

  nudges                              Nudge messages and response state

  xp_events                           Immutable record of earned or
                                      reversed XP

  achievements                        Achievement definitions

  user_achievements                   User achievement progress

  daily_stats                         Aggregated daily productivity
                                      statistics
  -----------------------------------------------------------------------

### 5.3 Suggested Table Design

#### `profiles`

-   `id` UUID, primary key, references `auth.users.id`
-   `username` text, unique
-   `display_name` text
-   `avatar_path` text, nullable
-   `created_at` timestamptz
-   `updated_at` timestamptz

Do not store unnecessary personal information in the profile.

#### `circles`

-   `id` UUID, primary key
-   `name` text
-   `description` text, nullable
-   `created_by` UUID, references profiles
-   `created_at` timestamptz

#### `circle_members`

-   `circle_id` UUID
-   `user_id` UUID
-   `role` text, constrained to supported roles
-   `joined_at` timestamptz
-   Composite primary key: (`circle_id`, `user_id`)

#### `circle_invites`

-   `id` UUID, primary key
-   `circle_id` UUID
-   `created_by` UUID
-   `invite_token_hash` text
-   `expires_at` timestamptz
-   `max_uses` integer
-   `uses_count` integer
-   `status` text
-   `created_at` timestamptz

Store a hash of high-entropy invitation tokens rather than reusable raw
secrets.

#### `devices`

-   `id` UUID, primary key
-   `user_id` UUID
-   `platform` text
-   `fcm_token` text
-   `app_version` text
-   `last_seen_at` timestamptz
-   `created_at` timestamptz

A user may have multiple devices. Push tokens must be refreshed and
invalidated when FCM reports them as invalid.

#### `alarm_permissions`

-   `id` UUID, primary key
-   `recipient_user_id` UUID
-   `sender_user_id` UUID
-   `enabled` boolean
-   `allow_recurring` boolean
-   `daily_limit` integer
-   `minimum_interval_minutes` integer
-   `max_days_ahead` integer
-   `created_at` timestamptz
-   `updated_at` timestamptz

Protected sleep windows and global recipient settings may be stored in a
separate settings table.

#### `alarms`

-   `id` UUID, primary key
-   `owner_user_id` UUID
-   `created_by_user_id` UUID
-   `recipient_user_id` UUID
-   `alarm_type` text: personal or remote
-   `scheduled_at` timestamptz
-   `timezone_id` text
-   `status` text
-   `recurrence_rule` text, nullable
-   `request_expires_at` timestamptz, nullable
-   `idempotency_key` text
-   `created_at` timestamptz
-   `updated_at` timestamptz

Use explicit status values such as `pending`, `accepted`, `scheduled`,
`cancel_requested`, `cancelled`, `completed`, `expired`, `rejected`, and
`unconfirmed`. Define allowed transitions in backend logic.

#### `alarm_events`

-   `id` UUID, primary key
-   `alarm_id` UUID
-   `event_type` text
-   `actor_user_id` UUID, nullable
-   `device_id` UUID, nullable
-   `metadata` jsonb
-   `created_at` timestamptz

This table provides an audit trail and helps debug alarm delivery and
state transitions.

#### `celebration_preferences`

-   `id` UUID, primary key
-   `user_id` UUID
-   `circle_id` UUID, nullable
-   `media_asset_id` UUID, nullable
-   `enabled` boolean
-   `audio_enabled` boolean
-   `created_at` timestamptz
-   `updated_at` timestamptz

A null `circle_id` represents the user's global default. Enforce one
default preference per user and one override per user/Circle.

#### `tasks`

-   `id` UUID, primary key
-   `created_by` UUID
-   `list_id` UUID, nullable
-   `title` text
-   `description` text, nullable
-   `visibility` text: private or shared
-   `status` text
-   `priority` text
-   `due_at` timestamptz, nullable
-   `completed_at` timestamptz, nullable
-   `created_at` timestamptz
-   `updated_at` timestamptz

Shared task-list membership and assignment should be represented
separately so Circle membership does not automatically grant access.

#### `xp_events`

-   `id` UUID, primary key
-   `user_id` UUID
-   `source_type` text
-   `source_id` UUID
-   `points` integer
-   `event_key` text, unique
-   `created_at` timestamptz

Use a unique event key to prevent duplicate awards. XP should be derived
from trusted events, not accepted as an arbitrary client-supplied
number.

### 5.4 Database Constraints and Indexes

-   Foreign keys for relationships.
-   Unique usernames where required.
-   Unique membership pairs.
-   Unique idempotency keys within the relevant operation scope.
-   Unique XP event keys.
-   Index alarms by recipient and scheduled time.
-   Index memberships by user and Circle.
-   Index tasks by list, owner, status, and due date.
-   Index XP events by user and creation date.
-   Add database constraints for valid statuses and non-negative limits.

### 5.5 Row Level Security (RLS)

RLS must be enabled on all user-facing tables.

Examples:

-   Users can read and update only their own private profile fields.
-   Circle members can read Circle data only when membership is active.
-   Only authorised Circle admins can manage Circle membership.
-   Private tasks are visible only to their owner.
-   Shared tasks are visible only to authorised list members.
-   Alarm recipients can read their incoming alarm records.
-   Alarm senders can read only the requests they created and the status
    fields intended for them.
-   XP events cannot be inserted directly by clients.
-   Sensitive permission changes must go through validated backend
    operations.

RLS policies must be tested with users who are not members, former
members, and users with different roles.

------------------------------------------------------------------------

## 6. Authentication and Authorisation

### 6.1 Authentication

Use Supabase Auth with email and password for the initial release.

Required flows:

-   Registration.
-   Email verification, according to the chosen launch policy.
-   Login.
-   Logout.
-   Password reset.
-   Session refresh.
-   Account deletion.

Social login can be added later if it provides measurable onboarding
value.

### 6.2 Session Handling

-   Use the supported Supabase client session management.
-   Store session material using platform-appropriate secure storage.
-   Never log access tokens or refresh tokens.
-   Clear local user-specific data on logout.
-   Handle expired sessions and revoked accounts.
-   Require fresh authentication for particularly sensitive account
    operations where appropriate.

### 6.3 Authorisation Model

Use role-based and relationship-based checks.

Roles:

-   **Circle owner:** Controls Circle settings and membership.
-   **Circle admin:** Can perform delegated management actions.
-   **Circle member:** Can access permitted Circle features.
-   **Task-list owner/member:** Controls or accesses a specific shared
    task list.
-   **Alarm sender/recipient:** Has narrowly scoped alarm permissions.

Being in the same Circle does not automatically grant permission to
schedule alarms or view private tasks. Alarm permissions are separate,
explicit recipient-controlled grants.

------------------------------------------------------------------------

## 7. API Requirements

### 7.1 API Style

Use HTTPS endpoints implemented as Supabase Edge Functions for sensitive
application operations.

Use JSON request and response bodies.

Common requirements:

-   Require a valid authenticated user for protected endpoints.
-   Derive the acting user ID from the verified session, not a
    client-supplied user ID.
-   Validate request bodies and reject unknown or invalid values.
-   Use consistent error codes.
-   Use idempotency keys for operations that may be retried.
-   Apply rate limits to invitation, alarm, and nudge endpoints.
-   Return only fields the caller is authorised to access.

### 7.2 Example API Catalogue

  ---------------------------------------------------------------------------------------
  Method                  Endpoint                                Purpose
  ----------------------- --------------------------------------- -----------------------
  POST                    `/functions/v1/circles`                 Create a Circle

  POST                    `/functions/v1/circles/invite`          Create an invitation

  POST                    `/functions/v1/circles/accept-invite`   Accept an invitation

  GET                     `/functions/v1/circles`                 List the user's Circles

  POST                    `/functions/v1/alarms/remote`           Request a remote alarm

  POST                    `/functions/v1/alarms/respond`          Accept or reject an
                                                                  alarm request

  POST                    `/functions/v1/alarms/scheduled`        Confirm local
                                                                  scheduling

  POST                    `/functions/v1/alarms/cancel`           Request alarm
                                                                  cancellation

  PUT                     `/functions/v1/alarms/permissions`      Update recipient
                                                                  permissions

  POST                    `/functions/v1/devices/register`        Register or refresh FCM
                                                                  token

  POST                    `/functions/v1/nudges`                  Send a nudge

  POST                    `/functions/v1/tasks`                   Create a task

  POST                    `/functions/v1/tasks/complete`          Complete a task

  GET                     `/functions/v1/leaderboard`             Retrieve Circle
                                                                  leaderboard

  DELETE                  `/functions/v1/account`                 Request account
                                                                  deletion
  ---------------------------------------------------------------------------------------

Endpoint names are proposed contracts, not deployed endpoints.

### 7.3 Example: Remote Alarm Request

**Request**

``` json
{
  "recipient_user_id": "recipient-uuid",
  "scheduled_at": "2026-12-22T06:30:00Z",
  "timezone_id": "Asia/Kolkata",
  "idempotency_key": "client-generated-unique-key",
  "message": "Time to wake up!"
}
```

**Backend processing**

1.  Verify the sender's authentication.
2.  Confirm the recipient exists and is eligible.
3.  Verify the recipient has authorised the sender.
4.  Check Circle and relationship rules where applicable.
5.  Enforce Sleep Shield limits and quiet windows.
6.  Validate scheduling horizon and expiry.
7.  Check the idempotency key.
8.  Create a pending alarm request.
9.  Dispatch a data notification through FCM to the recipient's
    registered device or devices.
10. Return the request ID and current request status.

**Example response**

``` json
{
  "alarm_id": "alarm-uuid",
  "status": "pending",
  "message": "Request created. Waiting for recipient device."
}
```

This response must not say the alarm has been scheduled.

### 7.4 Example: Local Scheduling Confirmation

After receiving and validating the request, the recipient device:

1.  Checks that the request is still valid.
2.  Checks current local permissions and alarm capability.
3.  Checks local duplicate state.
4.  Schedules the alarm using AlarmManager.
5.  Persists the local alarm record in Room.
6.  Sends a scheduling confirmation to the backend.

**Example response**

``` json
{
  "alarm_id": "alarm-uuid",
  "device_id": "device-uuid",
  "status": "scheduled",
  "scheduled_at": "2026-12-22T06:30:00Z"
}
```

The backend records the confirmation and makes the scheduled state
visible to the sender.

If scheduling fails, the device must report a meaningful failure state
rather than falsely confirming success.

### 7.5 API Error Format

Use a consistent error structure.

``` json
{
  "error": {
    "code": "ALARM_PERMISSION_DENIED",
    "message": "The recipient has not authorised this sender."
  }
}
```

Do not expose database internals, stack traces, privileged identifiers,
or secrets in production errors.

### 7.6 Realtime and Push Strategy

-   Use FCM for remote alarm requests and user-facing push
    notifications.
-   Use Supabase Realtime selectively for Circle activity and status
    updates where it materially improves the experience.
-   Do not create a permanent realtime subscription for every table by
    default.
-   The app must reconcile important state from the backend after
    reconnecting; push delivery is not guaranteed.
-   Do not rely on FCM to ring an alarm at its scheduled time.

------------------------------------------------------------------------

## 8. Remote Alarm Technical Architecture

### 8.1 End-to-End Flow

``` mermaid
sequenceDiagram
    participant S as Sender App
    participant B as Supabase Backend
    participant F as FCM
    participant R as Recipient App
    participant A as Android AlarmManager

    S->>B: Create remote alarm request
    B->>B: Authenticate and validate permissions
    B->>B: Enforce Sleep Shield and limits
    B->>F: Send request notification
    B-->>S: Request pending
    F->>R: Deliver alarm request
    R->>R: Validate request and local permissions
    R->>A: Schedule local alarm
    R->>B: Confirm local scheduling
    B->>B: Update alarm status
    B-->>S: Alarm scheduled
    A->>R: Trigger alarm event
    R->>R: Display alarm and confirmation flow
    R->>B: Report completion/confirmation
```

### 8.2 Alarm State Machine

``` mermaid
stateDiagram-v2
    [*] --> PendingDevice
    PendingDevice --> Rejected
    PendingDevice --> Expired
    PendingDevice --> Scheduled
    PendingDevice --> SchedulingFailed
    Scheduled --> CancelRequested
    CancelRequested --> Cancelled
    Scheduled --> Triggered
    Triggered --> Completed
    Triggered --> Unconfirmed
    Rejected --> [*]
    Expired --> [*]
    SchedulingFailed --> [*]
    Cancelled --> [*]
    Completed --> [*]
    Unconfirmed --> [*]
```

Actual implementation follows the canonical status enum defined in `docs/DATABASE_SCHEMA.md`. Every transition must be explicitly defined and validated.

### 8.3 Critical Alarm Rules

-   The recipient device schedules the alarm locally.
-   FCM is a request-delivery mechanism, not a timing mechanism.
-   A request must have an expiry.
-   Use unique request IDs and idempotency checks.
-   A duplicate FCM delivery must not create a duplicate alarm.
-   Backend authorisation and local validation must both occur.
-   Permission revocation must prevent future requests and invalidate
    pending requests.
-   Cancellation must be propagated to the recipient device when
    possible.
-   The backend must distinguish cancellation requested from
    cancellation confirmed.
-   Follow-up alarms are created only under recipient-configured rules.
-   A maths challenge must never be required to stop a ringing alarm.
-   Device-off and force-stop limitations must be communicated
    accurately.

#### Alarm Request Expiry Policy (Approved Baseline)

Let `leadTime = scheduled_at - now`:

-   **Minimum lead time:** `5 minutes`. Requests where `scheduled_at < now + 5 minutes` are rejected immediately with `ALARM_TOO_SOON`.
-   **Maximum scheduling horizon:** `7 days` (provisional default). Requests where `scheduled_at > now + 7 days` are rejected.
-   **Standard horizon (`leadTime >= 45 minutes`):** `request_expires_at = min(now + 24 hours, scheduled_at - 30 minutes)`.
-   **Short horizon (`5 minutes <= leadTime < 45 minutes`, including requests `< 30 minutes` before `scheduled_at`):** `request_expires_at = min(now + 15 minutes, scheduled_at - 2 minutes)`.

This rule is strictly monotonic and continuous at `leadTime = 45 minutes`, always guarantees at least a 3-minute delivery window (at the 5-minute minimum lead time) and a 2-minute safety buffer before `scheduled_at`, and caps idle pending requests at 24 hours.

-   **On expiry:** The backend transitions `pending_device -> expired` (via scheduled job plus lazy expiry checks on read/confirm).
-   **Recipient device enforcement:** The recipient device refuses to schedule if `now > request_expires_at` or `now >= scheduled_at - 2 minutes`.

### 8.4 Local Alarm Persistence and Recovery

Room should store at least:

-   Alarm ID.
-   Scheduled timestamp.
-   Time-zone ID.
-   Alarm type.
-   Current local status.
-   Associated notification/alarm identifiers.
-   Last backend sync timestamp.

On post-unlock reboot (`BOOT_COMPLETED`), package replacement, timezone change, clock change, or exact-alarm permission change, the app enqueues `AlarmReconciliationWorker` to load eligible alarms and re-register them if permissions and Android policies allow it. No Device-Encrypted Direct Boot mirror is maintained in Stage 5; users are informed to unlock the phone once after reboot so alarms resume.

On logout or account switch, `AccountTransitionBarrier` runs `CANCEL_LOCAL_ALARMS` before wiping Room so active ringing stops, all `AlarmManager` `PendingIntent`s (`PRIMARY`, `SNOOZE`, `FOLLOW_UP`, `RING_TIMEOUT`) are cancelled, and all alarm notifications are cleared.

On app launch or network recovery, reconcile local and backend state.
Avoid blindly recreating alarms without checking identifiers and status.

------------------------------------------------------------------------

## 9. Media and Celebration Architecture

### 9.1 Media Sources

-   Built-in Uplift media can be delivered through controlled app assets
    or Supabase Storage.
-   User-selected media should use Android Photo Picker.
-   Private media should remain local by default.
-   Upload media only when cross-device or Circle sharing is an explicit
    user-facing requirement.

### 9.2 Storage Model

Store media metadata separately from the actual media file.

Metadata may include:

-   Media ID.
-   Owner user ID.
-   Optional Circle ID.
-   Media type.
-   Storage path or local reference.
-   Audio enabled preference.
-   Visibility scope.
-   Created timestamp.

Do not store large media blobs directly in PostgreSQL.

### 9.3 Playback Rules

-   Celebration playback begins inside Uplift after the appropriate
    confirmation event.
-   Audio is user-controlled.
-   Respect device volume and audio focus.
-   Provide pause and stop controls.
-   Do not assume notification surfaces can autoplay arbitrary media.
-   Handle unavailable, deleted, or unsupported media gracefully.

------------------------------------------------------------------------

## 10. Gamification and Leaderboard Architecture

### 10.1 XP Ledger

XP should be recorded as individual events in `xp_events`.

Do not simply trust a client request such as "add 20 XP".

The backend should validate the source event and issue the reward once.

### 10.2 Reward Processing

Examples of valid reward sources:

-   Confirmed wake-up.
-   Eligible task completion.
-   Valid shared task completion.
-   Verified challenge completion.

Use unique event keys to prevent duplicate awards.

### 10.3 Leaderboard Calculation

For the MVP:

-   Calculate daily and weekly totals from trusted XP events.
-   Scope results to a Circle.
-   Apply membership and visibility checks.
-   Define a consistent timezone policy for day/week boundaries.
-   Keep lifetime XP separate from period rankings.

Precomputed aggregate tables or scheduled jobs can be introduced if
query performance later requires them.

------------------------------------------------------------------------

## 11. Security Requirements

### 11.1 Transport and Secret Management

-   All network communication must use HTTPS.
-   Never embed Supabase service-role keys in the app.
-   Never embed FCM server credentials in the app.
-   Store privileged secrets in Edge Function secrets/environment
    configuration.
-   Do not log access tokens, refresh tokens, passwords, or private
    media URLs.
-   Rotate credentials if exposure is suspected.

### 11.2 Authentication and Access Control

-   Validate user sessions server-side.
-   Enable RLS on user-facing tables.
-   Deny access by default.
-   Verify membership and roles for every Circle operation.
-   Verify list membership for shared tasks.
-   Require explicit recipient permission for remote alarms.
-   Keep alarm permissions separate from Circle membership.
-   Validate all sensitive actions in trusted backend code.

### 11.3 Remote Alarm Abuse Prevention

-   Pre-authorisation by the recipient.
-   Global and per-sender limits.
-   Minimum intervals between requests.
-   Scheduling horizon restrictions.
-   Quiet windows.
-   Request expiry.
-   Rate limiting.
-   Replay protection.
-   Idempotency.
-   Permission revocation.
-   Block functionality.
-   Audit events for important alarm state changes.

### 11.4 Data Privacy

-   Personal tasks are private by default.
-   Users choose which Circles can see wake-up status.
-   Do not expose full alarm details to unrelated Circle members.
-   Do not collect contacts, location, microphone, or unrelated device
    data for the MVP.
-   Use the Photo Picker instead of broad media access.
-   Provide account deletion and a clear data-retention policy.
-   Restrict celebration media to its intended audience.

### 11.5 Input Validation

Validate:

-   UUIDs and object identifiers.
-   Timestamps and time zones.
-   Alarm scheduling horizons.
-   Recurrence rules.
-   Task lengths and descriptions.
-   Invitation expiry and usage limits.
-   Media types and upload sizes.
-   XP source and event uniqueness.

### 11.6 Security Testing

Test at minimum:

-   Unauthenticated requests.
-   Cross-user data access.
-   Non-member access to Circles.
-   Former member access after removal.
-   Private task access by another user.
-   Unauthorised remote alarm requests.
-   Replayed requests.
-   Duplicate XP events.
-   Forged client-supplied user IDs.
-   Expired invitation reuse.
-   FCM token misuse.
-   Malicious or oversized media uploads.

------------------------------------------------------------------------

## 12. Deployment Plan

### 12.1 Development Environment

-   Android Studio on the developer machine.
-   Git and GitHub for version control.
-   Separate local/debug and production configuration.
-   Supabase development project.
-   Android emulator and physical Android devices.
-   Environment-specific configuration without committing secrets.

### 12.2 Backend Environments

Prefer separate Supabase projects for development and production when
practical.

Development: - Test accounts and sample data. - Database migrations. -
Edge Function testing. - FCM test configuration.

Production: - Real user data. - Restricted credentials. - Production RLS
policies. - Monitoring and backups appropriate to the selected plan.

Apply schema changes through version-controlled SQL migrations. Avoid
making undocumented production-only schema changes through the
dashboard.

### 12.3 Android Build Types

**Debug build** - Used for local development. - Debug logging enabled. -
Connects to development backend.

**Release build** - Signed with the release signing key. - Connects to
production configuration. - Debug logging disabled. -
Minification/obfuscation tested before enabling for release.

### 12.4 Private Beta

-   Distribute signed APKs or use an appropriate private testing
    distribution service.
-   Start with a small group of trusted testers.
-   Test on multiple Android manufacturers and OS versions.
-   Collect crash reports and structured feedback.
-   Do not use real sensitive data in test accounts.
-   Keep a clear version and update process.

### 12.5 Public Deployment

When the MVP is stable:

1.  Complete security and privacy review.
2.  Prepare privacy policy and terms.
3.  Configure production Supabase project.
4.  Configure production FCM.
5.  Generate signed release artifact.
6.  Complete Play Console testing and policy requirements.
7.  Roll out gradually.
8.  Monitor crashes, alarm failures, backend errors, and usage.
9.  Maintain a rollback and hotfix process.

### 12.6 CI/CD

A lightweight GitHub Actions pipeline should eventually:

-   Run Kotlin compilation.
-   Run unit tests.
-   Run lint and static checks.
-   Build debug APK.
-   Run backend tests or migration checks where feasible.
-   Build release artifacts only from approved branches/tags.

Do not add complex deployment automation before the basic app builds
reliably.

------------------------------------------------------------------------

## 13. Testing Strategy

### 13.1 Unit Tests

Test:

-   Alarm validation and state transitions.
-   Sleep Shield rules.
-   XP calculations.
-   Task permission rules.
-   Date and time-zone calculations.
-   Repository and use-case logic.

### 13.2 Integration Tests

Test:

-   Authentication and session refresh.
-   Edge Function requests.
-   Database RLS policies.
-   FCM token registration.
-   Remote alarm request and confirmation.
-   Task and XP persistence.
-   Media metadata and access.

### 13.3 Android Device Tests

Test:

-   Alarm scheduling.
-   Exact-alarm permission denied and granted.
-   Notification permission denied and granted.
-   Reboot recovery.
-   Time-zone changes.
-   Network unavailable at request time.
-   App process death.
-   Device locked.
-   Battery saver and manufacturer restrictions.
-   Alarm cancellation and permission revocation.

### 13.4 End-to-End Scenarios

**Scenario A: Successful remote alarm** 1. Sender and recipient are
authenticated. 2. Recipient authorises sender. 3. Sender creates
request. 4. Recipient receives request. 5. Recipient device schedules
locally. 6. Backend confirms scheduled state. 7. Alarm rings at the
supported scheduled time. 8. Recipient confirms waking up. 9.
Celebration is shown.

**Scenario B: Unauthorised sender** 1. Sender creates a remote alarm
request. 2. Backend detects missing permission. 3. Request is rejected.
4. No FCM alarm request is dispatched. 5. Sender receives a safe error
response.

**Scenario C: Duplicate delivery** 1. Same request is delivered twice.
2. Device recognises the existing request ID. 3. Only one local alarm is
scheduled. 4. Backend retains one logical alarm record.

**Scenario D: Permission revoked** 1. Recipient revokes sender
permission. 2. Backend blocks future requests. 3. Pending requests are
invalidated. 4. Cancellation is sent to the recipient device where
possible. 5. UI reports cancellation state accurately.

------------------------------------------------------------------------

## 14. Observability and Operations

Track operational events without collecting unnecessary personal
content.

Useful events and metrics:

-   API request latency and error rate.
-   Edge Function failures.
-   Authentication failures.
-   FCM send failures.
-   Invalid FCM tokens.
-   Remote alarm request-to-device-delivery latency.
-   Local scheduling success/failure.
-   Cancellation propagation outcomes.
-   App crash-free sessions.
-   Database connection and query performance.
-   Storage usage.

Do not log message bodies, private task descriptions, tokens, or
sensitive media contents.

For alarms, distinguish: - Backend accepted request. - FCM dispatch
attempted. - Device received request, if acknowledged. - Device
scheduled alarm. - Alarm triggered locally, if reported. - Wake-up
confirmed.

These are different events and must not be collapsed into a single
"success" metric.

------------------------------------------------------------------------

## 15. Technical Decisions and Rationale

  -----------------------------------------------------------------------
  Decision                Selected approach       Reason
  ----------------------- ----------------------- -----------------------
  Android language        Kotlin                  Native Android support
                                                  and modern language
                                                  features

  UI framework            Jetpack Compose         Declarative UI and
                                                  Kotlin integration

  App architecture        MVVM + repositories     Clear separation and
                                                  testability

  Backend                 Supabase                Managed auth, database,
                                                  storage, and functions

  Database                PostgreSQL              Relational data,
                                                  constraints,
                                                  transactions, SQL

  Authentication          Supabase Auth           Reduces custom auth
                                                  implementation

  Backend logic           Edge Functions          Keeps privileged logic
                                                  and secrets server-side

  Push delivery           FCM                     Standard Android push
                                                  delivery

  Alarm execution         AlarmManager            Local scheduling rather
                                                  than relying on network
                                                  delivery at alarm time

  Local database          Room                    Persist alarm state and
                                                  support recovery

  Settings                DataStore               Lightweight preference
                                                  storage

  Media selection         Photo Picker            Avoid broad storage
                                                  permission

  Media playback          Media3                  Native playback
                                                  controls and media
                                                  support

  Version control         GitHub                  Collaboration, history,
                                                  and CI

  Architecture style      Modular monolith        Lower operational
                                                  complexity for MVP

  Deployment              Signed APK/private beta Validate with a small
                          first                   tester group before
                                                  public release
  -----------------------------------------------------------------------

### 15.1 Alternatives Considered

**Firebase as the complete backend**

Firebase offers authentication, database, storage, and push services.
Supabase is preferred here because Uplift's relational data and
permission model fit PostgreSQL well, while FCM can still be used for
Android push.

**Custom Node.js backend**

A custom backend offers flexibility but adds server deployment,
maintenance, authentication integration, monitoring, and operational
overhead. It is unnecessary for the initial MVP.

**Push notification as the alarm trigger**

Rejected because push delivery is not a dependable real-time alarm
scheduler. FCM should deliver the request in advance; AlarmManager
should execute the alarm locally.

**Microservices**

Rejected for the MVP because independent services would add deployment
and debugging complexity without a demonstrated need.

**Broad gallery/storage permissions**

Rejected because the Android Photo Picker can support user-selected
media with less access to personal files.

------------------------------------------------------------------------

## 16. Open Technical Decisions

The following details must be confirmed during implementation planning:

1.  **Minimum supported Android API level:** RESOLVED — `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36`.
2.  **Exact-alarm permission strategy and user onboarding:** RESOLVED — Use `SCHEDULE_EXACT_ALARM` only. Do not use `USE_EXACT_ALARM` without a separate Google Play policy eligibility review.
3.  **Remote request approval model:** RESOLVED — Pre-authorised senders auto-schedule on recipient devices without per-request approval (`pending_device -> scheduled`).
4.  **Default Sleep Shield quotas and quiet-window behaviour:** PROVISIONAL DEFAULTS (centralised in `AppConfig`, mirrored server-side) — 3 incoming remote alarms/day, 30-minute minimum interval, 7-day scheduling horizon, 15-minute wake-up confirmation window, and the Alarm Request Expiry Policy in §8.3. Quiet-window defaults remain configurable.
5.  **Celebration media locality & sharing:** RESOLVED — Personal gallery media stays local by default; device-local Circle celebration overrides are allowed without upload; explicit `share_with_circle` control triggers upload to private Storage. Use Photo Picker for images/GIFs/videos and `ACTION_OPEN_DOCUMENT` (`audio/*`) for audio.
6.  **Maximum supported media size and duration:** PROVISIONAL DEFAULTS — 15 MB maximum upload size, 15 seconds maximum video duration.
7.  **Leaderboard XP & anti-abuse:** RESOLVED (attribution) — Circle leaderboards sum **Circle-attributed XP only** (personal tasks/wake-ups contribute to personal XP only). Exact XP amounts and anti-abuse caps remain provisional.
8.  **Shared task comments:** RESOLVED — Basic text comments on shared tasks are included in Version 1; attachments and advanced discussion features are deferred.
9.  Retention period for alarm event history.
10. Production monitoring and crash-reporting provider.
11. Whether a later iOS version uses native Swift/SwiftUI alarm capabilities or a shared cross-platform layer.
12. **Circle membership, invitation, Realtime, and deep-link architecture (Stage 4):** RESOLVED — Link/code invitations only (SHA-256 `token_hash`, validated preview with explicit **Accept & Join** / **Decline**, no direct username invites); exact Owner/Admin/Member role matrix; owners with other members must transfer ownership before leaving and sole owners must delete the Circle (future `delete-account` requires explicit resolution); `public.profiles` RLS stays self-only with `get_circle_members_with_profiles` SECURITY DEFINER RPC returning safe co-member fields only; private `circle-images` bucket (`5 MiB`, magic-byte validation via `upload-circle-image`) and Photo Picker included; provisional Circle limits centralized in `AppConfig` and mirrored server-side. Single-owner consistency between `circles.owner_user_id` and `circle_members.role = 'owner'` is enforced at commit by `DEFERRABLE INITIALLY DEFERRED` constraint triggers plus transactional RPCs. Realtime (`realtime-kt 3.1.4` over `ktor-client-okhttp 3.1.2`) is used strictly as untrusted invalidation hints backed by reconnect/foreground reconciliation, Room set-difference purge, and `AccountTransitionBarrier` teardown. Unauthenticated invite deep links (`uplift://circles/join?token=...`) survive process death via a short-lived Tink-encrypted `EncryptedPendingInviteStore` (30-min TTL, distinct AAD, never stored in Room, Navigation args, `SavedStateHandle`, or logs).

13. **Local Alarm Engine (Stage 5):** RESOLVED — Uses `SCHEDULE_EXACT_ALARM` (`setAlarmClock`) with explicitly consented, clearly labelled `setAndAllowWhileIdle` approximate fallback when exact access is denied (never labelled `Scheduled`). Uses post-unlock `BOOT_COMPLETED` restoration (no Direct Boot DE mirror in Stage 5). Supports distinct **Snooze** (`5/10/15` min default `10`, max `3`) and **Follow-Up** (`5/10/15/30` min default `10`) lifecycles on separate `PendingIntent` slots. Reduces ringing volume to ~35% during the S-028 maths challenge and restores 100% if abandoned; **Stop alarm** is always immediately available. Uses a separately scheduled, persisted `AlarmManager` auto-silence timeout (`15` min) that closes the original occurrence's confirmation window immediately while allowing any configured Follow-Up to open a fresh occurrence. Uses 3 notification channels (`uplift_alarm_ringing`, `uplift_alarm_fallback_audible` with `USAGE_ALARM` + `FLAG_INSISTENT`, and `uplift_alarm_status`), accounting for `FLAG_INSISTENT`'s documented stop-on-open behavior by promoting to foreground audio on activity launch and communicating notification, channel, and DND limitations transparently.

These decisions should be resolved before the relevant feature is
implemented, not guessed in production code.

------------------------------------------------------------------------

## 17. MVP Technical Acceptance Criteria

The technical MVP is ready for private beta when:

-   Android app builds and installs on supported test devices.
-   Authentication and session handling work.
-   RLS tests confirm user and Circle data isolation.
-   Circle creation, invitation, joining, and membership permissions
    work.
-   Remote alarm permissions are enforced server-side.
-   Sleep Shield limits are enforced server-side.
-   Remote alarm requests are delivered and deduplicated.
-   Receiving devices schedule alarms locally and report scheduling
    status.
-   Alarm cancellation and permission revocation are handled safely.
-   Reboot and time-zone behaviour have been tested.
-   Wake-up confirmation and celebration playback work.
-   Private and shared tasks enforce correct access.
-   XP cannot be forged through direct client requests.
-   Circle leaderboards return correctly scoped results.
-   No privileged backend secrets are embedded in the Android app.
-   Critical flows have automated tests and real-device test coverage.
-   Known Android alarm limitations are clearly communicated to users.

------------------------------------------------------------------------

## 18. Final Architecture Recommendation

Build Uplift as a **native Kotlin and Jetpack Compose Android
application backed by Supabase**, with PostgreSQL as the system of
record, Supabase Edge Functions for trusted business logic, and Firebase
Cloud Messaging for push delivery.

Keep alarm scheduling and execution on the recipient's Android device
using AlarmManager, with Room maintaining local alarm state. Use
server-side permission enforcement, RLS, idempotency, and audit events
to protect the remote alarm system.

Start with a modular monolith and a small number of well-defined backend
functions. Add infrastructure only when actual product usage
demonstrates the need.

**Primary engineering priority:** Make remote alarms secure,
understandable, and dependable under supported Android conditions before
expanding the product with additional social and productivity features.

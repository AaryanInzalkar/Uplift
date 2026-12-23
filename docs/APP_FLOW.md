# Uplift — Complete App Flow & Screen Specification

**Document type:** UX Flow / Screen-Level Product Specification  
**Version:** 1.0  
**Product:** Uplift  
**Related documents:** Uplift PRD v1.0, Uplift TRD v1.0  
**Platform:** Android first  
**Audience:** Product designer, Android developer, backend developer, QA engineer, and AI coding agents  
**Status:** Proposed implementation baseline for the MVP

---

## 0. How to Use This Document

This document translates Uplift's product requirements into explicit screen behaviour. It defines the user-visible screens, entry points, controls, navigation, state transitions, and expected outcomes.

An implementation agent should use this document together with the PRD and TRD:

- **PRD:** Defines what Uplift is and what the product must do.
- **TRD:** Defines the technical architecture and implementation constraints.
- **This document:** Defines how users move through the app and what each screen must do.

### 0.1 Requirement language

- **MUST:** Required for the MVP. Do not omit.
- **SHOULD:** Recommended unless a documented technical limitation prevents it.
- **MAY:** Optional enhancement that must not block the MVP.
- **TBD:** A product decision remains open. The recommended default is stated so implementation can proceed.

### 0.2 Product decisions fixed by this document

The following defaults remove ambiguity from the PRD:

1. The app is Android-first and uses the five primary tabs: **Home, Circles, Tasks, Activity, Profile**.
2. A top-level notification/inbox action is available from the main app shell.
3. Personal tasks are private by default.
4. Circle membership does not automatically grant access to every shared task list or remote alarm permission.
5. A recipient authorises trusted alarm senders in advance. An already-authorised sender does **not** need the recipient to approve every individual alarm request.
6. The receiving device, not the sender or backend, schedules the actual remote alarm locally.
7. The recipient can stop a ringing alarm at any time. Completing the wake-up challenge is required only to record a **confirmed wake-up**, not to stop the alarm.
8. The maths challenge is the default confirmation method for the MVP. The user can disable the challenge in settings; if disabled, an explicit **Confirm I'm awake** action confirms the wake-up.
9. A follow-up alarm is optional, recipient-controlled, and configured in advance.
10. Celebration settings have one global default and optional per-Circle overrides.
11. A personal gallery item stays local unless the user explicitly enables sharing with a Circle. Sharing requires uploading an eligible copy to Uplift storage.
12. Circle leaderboards are included. Global leaderboards are excluded.
13. Full chat, shared calendar, AI assistant, public feeds, and iOS are outside Version 1.
14. The interface should use plain, supportive language. It must not shame users for missed tasks or unconfirmed alarms.
15. Circle invitations use link/code invites only with a post-validation preview (**Accept & Join** / **Decline**; declining never consumes a use). Direct username invitations are excluded from Stage 4 to avoid public user discovery and enumeration spam.
16. Circle roles follow a single-owner matrix: **Owner** (full management, role changes, ownership transfer, delete), **Admin** (edit Circle, manage invites, remove members only), and **Member** (view, mute/block, leave). Owners with other members must transfer ownership before leaving; sole owners must delete the Circle; future account deletion requires explicit resolution of owned Circles.
17. Unimplemented future-stage actions (such as shared tasks, leaderboards, nudges, and remote alarms on Circle Detail / Member Profile) are omitted until their respective stages land so zero dead controls appear.

### 0.3 Terms used in the interface

| Term | Meaning |
|---|---|
| Circle | A private group of trusted people |
| Remote alarm | An alarm scheduled on another user's authorised device |
| Sender | The person requesting a remote alarm |
| Recipient | The person whose device will ring |
| Sleep Shield | Recipient-controlled limits and protection for remote alarms |
| Nudge | A lightweight reminder sent to another user |
| Shared task list | A task list with explicitly managed membership |
| Wake-up confirmed | Recipient completed the configured confirmation action |
| Unconfirmed | Alarm was stopped or ended without successful wake-up confirmation |
| XP | Points awarded for eligible productive activities |

---

# 1. Application Navigation Model

## 1.1 Primary navigation

The app uses a persistent bottom navigation bar after authentication.

| Tab | Route | Main purpose |
|---|---|---|
| Home | `/home` | Daily overview, next alarm, quick actions, progress |
| Circles | `/circles` | Circle list, members, shared group activity |
| Tasks | `/tasks` | Personal tasks and shared task lists |
| Activity | `/activity` | XP, streaks, achievements, challenges, leaderboards |
| Profile | `/profile` | Profile, settings, permissions, privacy |

The bottom navigation MUST remain visible on the five root tabs. It MUST be hidden on full-screen alarm execution, authentication, onboarding, and focused editing flows where it would obstruct the task.

### Bottom navigation behaviour

- Tapping a tab navigates to that tab's root.
- Tapping the currently selected tab returns it to that tab's root if the user is in a nested screen under that tab.
- Preserve each tab's scroll position and filter state while switching tabs when practical.
- Re-selecting a tab must not create duplicate copies of the same root screen.
- Back from a tab root follows the app's normal exit policy; it must not unexpectedly switch to another tab.
- The selected tab must be visually distinct and accessible to screen readers.

## 1.2 Global app bar

On the five main tabs, show:

- Current screen title.
- Notification/inbox icon with unread count when applicable.
- Profile avatar is not required in the app bar because Profile is in bottom navigation.

The notification action opens `/inbox`.

Nested screens show a back arrow and a concise title. A contextual overflow menu may be used only for secondary actions such as edit, leave, or report.

## 1.3 Navigation map

```mermaid
flowchart TD
    Splash --> AuthGate{Authenticated?}
    AuthGate -->|No| Welcome
    Welcome --> Login
    Welcome --> Signup
    Login --> Home
    Signup --> VerifyEmail
    VerifyEmail --> ProfileSetup
    ProfileSetup --> Onboarding
    Onboarding --> Home

    Home --> AlarmList
    Home --> AlarmEditor
    Home --> CircleDetail
    Home --> TaskDetail
    Home --> Inbox

    CirclesTab[Circles tab] --> CircleList
    CircleList --> CreateCircle
    CircleList --> JoinCircle
    CircleList --> CircleDetail
    CircleDetail --> CircleMembers
    CircleDetail --> CircleLeaderboard
    CircleMembers --> MemberProfile
    MemberProfile --> RemoteAlarmEditor
    MemberProfile --> SendNudge

    TasksTab[Tasks tab] --> TaskHub
    TaskHub --> TaskEditor
    TaskHub --> SharedLists
    SharedLists --> SharedListDetail
    SharedListDetail --> TaskEditor
    SharedListDetail --> TaskDetail

    ActivityTab[Activity tab] --> ActivityOverview
    ActivityOverview --> Achievements
    ActivityOverview --> Challenges
    ActivityOverview --> Leaderboards

    ProfileTab[Profile tab] --> Profile
    Profile --> Settings
    Settings --> AlarmSettings
    Settings --> SleepShield
    Settings --> TrustedContacts
    Settings --> CelebrationSettings
    Settings --> NotificationSettings
    Settings --> PrivacySettings
    Settings --> AccountSettings

    AlarmRinging --> WakeChallenge
    WakeChallenge --> Celebration
    AlarmRinging --> AlarmStoppedUnconfirmed
```

## 1.4 Global navigation and overlay rules

- System permission prompts are launched only after an in-app explanation and user action.
- Destructive actions use a confirmation dialog or bottom sheet.
- Success messages use a short snackbar or inline confirmation. Do not interrupt the user with a modal for routine success.
- Network failures preserve unsent form input.
- Back navigation from an unsaved form prompts: **Discard changes?** with **Keep editing** and **Discard**.
- Deep links must verify authentication and authorisation before opening private content.
- If a deep link points to a Circle or task the user cannot access, show a safe unavailable screen; do not expose whether private content exists.
- If a user is logged out, save a safe continuation destination where possible, route to authentication, and return after login only after rechecking permissions.

---

# 2. Application Entry, Authentication, and Onboarding

## 2.1 S-001 — Splash / App Bootstrap

**Route:** `/splash`  
**Entry:** App launch.

### Purpose
Initialise the app and determine the correct destination.

### UI
- Uplift logo and wordmark.
- Neutral loading indicator.
- No interactive controls.

### Behaviour
1. Load local app configuration.
2. Restore the authentication session.
3. Check whether a valid session exists.
4. If authenticated, load the user's profile and onboarding status.
5. Route to Home if setup is complete.
6. Route to profile setup/onboarding if setup is incomplete.
7. Route to Welcome if no valid session exists.

### States
- **Loading:** Logo and progress indicator.
- **Success/authenticated:** Navigate to Home.
- **Success/new account:** Navigate to the next incomplete onboarding step.
- **Unauthenticated:** Navigate to Welcome.
- **Error:** Show a lightweight retry screen if required initial configuration cannot be loaded. Provide **Retry** and **Sign out** only if a recoverable session exists.

### Acceptance criteria
- Splash is not displayed longer than needed for bootstrap.
- A user must not see another user's cached data while accounts are changing.
- Authentication failure must not create an infinite loading loop.

---

## 2.2 S-002 — Welcome

**Route:** `/welcome`  
**Entry:** No authenticated session.

### UI
- Uplift logo.
- Headline: **Grow together. Get things done.**
- Short description: “Build better routines with people who keep you moving.”
- Primary button: **Create account**
- Secondary button: **Log in**
- Terms and Privacy Policy links.

### Actions
- **Create account:** Open Sign Up.
- **Log in:** Open Login.
- **Terms / Privacy Policy:** Open the approved legal page in an in-app browser or system browser.

### States
- **Default:** All actions enabled.
- **Loading:** Only if legal content is fetched; account buttons remain usable.
- **Error:** If legal content cannot load, show a retry message. Authentication entry remains available.
- **Empty:** Not applicable.

### Navigation
- Create account → S-004 Sign Up.
- Log in → S-003 Login.

---

## 2.3 S-003 — Login

**Route:** `/login`  
**Entry:** Welcome, expired session, or sign-out.

### Fields
- Email.
- Password.
- Password visibility toggle.

### Actions
- **Log in:** Validate fields, submit credentials, then load profile.
- **Forgot password?:** Open S-005 Forgot Password.
- **Create account:** Open S-004 Sign Up.
- **Back:** Return to Welcome.

### Validation
- Email is required and must have valid email syntax.
- Password is required.
- Trim leading/trailing whitespace from email; do not silently trim password.
- Disable submit while request is in progress.

### Success
- Valid credentials → route to Home or first incomplete onboarding screen.
- Show no unnecessary success modal.

### Error states
- Invalid credentials: “Email or password is incorrect.”
- Unverified email, if verification is enabled: explain that verification is required and provide **Resend email**.
- Network error: “Couldn't connect. Check your connection and try again.”
- Rate limited: show retry guidance without revealing account-sensitive information.
- Unknown error: generic safe message and retry.

### Empty state
- Empty fields show inline helper errors only after submit or field interaction.

---

## 2.4 S-004 — Sign Up

**Route:** `/signup`

### Fields
- Email.
- Password.
- Confirm password.
- Checkbox: agree to Terms and Privacy Policy.

### Actions
- **Create account:** Validate and submit.
- **Already have an account? Log in:** Open Login.
- **Show/hide password:** Toggle visibility.

### Validation
- Email required and valid.
- Password must satisfy the configured minimum security policy. Display the policy before the user submits.
- Confirm password must match.
- Terms acceptance is required.
- Do not invent additional personal data requirements.

### Success
- If email verification is enabled → S-006 Verify Email.
- If verification is not required by the chosen auth configuration → S-007 Profile Setup.
- Show “Account created” inline or as a snackbar.

### Errors
- Email already registered: “An account with this email may already exist. Try logging in.”
- Weak password: show the password rule.
- Network/unknown error: retain entered email and show retry.
- Rate limit: explain that the user should try again later.

---

## 2.5 S-005 — Forgot Password

**Route:** `/forgot-password`

### UI
- Email field.
- **Send reset link** button.
- Back to Login link.

### Behaviour
- Validate email format.
- Submit password reset request.
- Do not reveal whether an email address is registered.

### Success
- Show confirmation: “If an account exists for this email, a reset link has been sent.”
- Provide **Back to login**.

### Errors
- Invalid email format.
- Network failure with retry.
- Rate limit message.

### Empty state
- Initial email field is empty.

---

## 2.6 S-006 — Verify Email

**Route:** `/verify-email`

### UI
- Message indicating a verification email was sent.
- Masked email address.
- **I've verified** button.
- **Resend email** button.
- **Change email** action.

### Behaviour
- **I've verified:** Re-check auth state. If verified, open Profile Setup.
- **Resend email:** Request another verification email; enforce provider cooldown.
- **Change email:** Return to Sign Up with email editable or open a controlled edit state.

### States
- Pending verification.
- Resend in progress.
- Verified success.
- Resend cooldown.
- Network/provider error.

---

## 2.7 S-007 — Profile Setup

**Route:** `/onboarding/profile`

### Fields
- Display name — required.
- Username — required and unique.
- Profile photo — optional; use system photo picker.
- Optional short bio — may be omitted in MVP if it delays delivery.

### Actions
- **Continue:** Validate and save profile.
- **Choose photo:** Launch Android Photo Picker.
- **Remove photo:** Return to default avatar.
- **Back:** Return to Verify Email or Sign Up as appropriate.

### Validation
- Display name must be non-empty and within the app's configured length.
- Username must satisfy allowed character rules and uniqueness.
- Show username availability feedback.
- Do not require a profile photo.

### Success
- Save profile and open S-008 Onboarding Overview.

### Errors
- Username taken: suggest trying another username.
- Upload failure: keep profile data and allow continuing without photo.
- Network failure: retain field values and retry.

### Empty state
- Default avatar, blank text fields, no photo.

---

## 2.8 S-008 — Onboarding Overview

**Route:** `/onboarding`

### Purpose
Explain the core value and guide initial setup without requiring users to configure every feature immediately.

### UI
Three short onboarding cards:
1. Wake up together.
2. Build habits and finish tasks.
3. Make progress with your Circle.

Buttons:
- **Get started**
- **Skip for now**

### Behaviour
- Get started opens the setup checklist.
- Skip for now opens Home with a persistent, dismissible setup reminder.
- Onboarding must not block access to the app.

---

## 2.9 S-009 — Initial Setup Checklist

**Route:** `/onboarding/setup`

### Checklist items
- Create or join a Circle.
- Set up first personal alarm.
- Configure notification preferences.
- Configure remote alarm permissions (can be skipped).
- Choose wake-up celebration (can be skipped).

### Actions
- Each row opens the relevant feature setup screen.
- **Finish setup** opens Home.
- **Do this later** opens Home.

### Completion behaviour
- Mark completed items individually.
- Do not request every Android permission at launch.
- Ask for a permission only when the user starts a feature that needs it.

### Empty state
- All checklist items incomplete.

### Error state
- If an item fails to save, keep it incomplete and show a retry action on that row.

---

# 3. Main Application Screens

## 3.1 S-010 — Home

**Route:** `/home`  
**Tab:** Home  
**Entry:** Successful login/onboarding or Home tab.

### Purpose
Show the user's daily overview and the most useful next actions.

### Layout order
1. Greeting and current date.
2. Daily progress summary.
3. Next upcoming alarm card.
4. Quick actions.
5. Today's tasks preview.
6. Circle activity preview.
7. Daily challenge preview, if available.

### Components and behaviour

**A. Daily progress**
- Show completed tasks versus active tasks for today.
- Show XP earned today.
- Show current streak only if the user has one.
- Tapping progress opens Activity Overview.

**B. Next alarm card**
- If an alarm exists: show time, label, and whether it is personal or remote.
- **View alarms:** Open Alarm List.
- Tapping the card: Open Alarm Details.
- If no alarm exists: show “No upcoming alarms” and **Set an alarm**.

**C. Quick actions**
- **Set alarm:** Open Personal Alarm Editor.
- **Ask a friend to wake me:** Open Circle/member selector for a remote alarm permission flow.
- **Add task:** Open Task Editor.
- **Send a nudge:** Open Circle/member selector then Send Nudge.
- **Create Circle:** Open Create Circle if user has no Circle; otherwise open Circle List.

**D. Today's tasks**
- Display up to a small number of due/active personal tasks and shared assigned tasks.
- Checkbox completes the task after confirmation only if needed by the task rules.
- **View all:** Open Tasks tab.
- Tapping a task opens Task Details.

**E. Circle activity**
- Display only updates visible to the user.
- **View Circle:** Open the relevant Circle Detail.
- If no Circles exist: prompt the user to create or join one.

**F. Daily challenge**
- Show challenge title, progress, and XP reward.
- **View challenge:** Open Challenge Details.
- If no challenge is available, omit the card rather than showing an empty panel.

### Home empty states
- New user: welcome message, setup prompt, and quick actions.
- No alarms: “No upcoming alarms” + **Set an alarm**.
- No tasks: “Your day is clear” + **Add a task**.
- No Circles: “Productivity is better together” + **Create a Circle** / **Join a Circle**.
- No activity: show a gentle first-step prompt; do not show fabricated progress.

### Home error states
- If a section fails to load, show an inline error in that section with **Retry**.
- Other loaded sections remain usable.
- If all content fails, show a page-level retry state.
- Do not replace failed values with zero in a way that looks like actual user data.

---

## 3.2 S-011 — Inbox / Notifications

**Route:** `/inbox`  
**Entry:** Notification icon from main app bar or push notification deep link.

### Tabs or filters
- All.
- Alarms.
- Circles.
- Tasks and nudges.
- System.

### Notification row contents
- Actor/system label.
- Short message.
- Timestamp.
- Read/unread state.
- Relevant icon.
- Optional quick action when safe.

### Examples
- “Your remote alarm for 6:30 AM was scheduled.”
- “A friend invited you to Study Group.”
- “You received a nudge: Start studying.”
- “A shared task was assigned to you.”

### Actions
- Tap row: open associated screen after permission check.
- **Mark all as read:** Mark visible notifications read.
- **Clear notification:** Remove from inbox if product policy allows; this does not delete the underlying alarm/task.
- Filter tabs: update list.
- Back: return to previous screen.

### Empty states
- All: “You're all caught up.”
- Alarms: “No alarm updates.”
- Circles: “No Circle notifications.”
- Tasks/nudges: “No task or nudge updates.”
- System: “No system updates.”

### Error states
- Load failure with Retry.
- Expired/deleted target: show “This activity is no longer available” and keep the notification removable.
- User no longer authorised: show unavailable message; do not reveal protected details.

### Notification behaviour
- Opening a notification must mark it read.
- Push notification delivery and inbox persistence are separate. If an event must appear in the inbox, persist it server-side.
- Do not treat tapping a push notification as approving a remote alarm.

---

# 4. Alarm Screens and Flows

## 4.1 Alarm navigation overview

```mermaid
flowchart TD
    Home --> AlarmList
    Home --> PersonalAlarmEditor
    AlarmList --> PersonalAlarmEditor
    AlarmList --> AlarmDetails
    AlarmDetails --> PersonalAlarmEditor
    CircleMember --> RemoteAlarmEditor
    Home --> CircleSelector
    CircleSelector --> RemoteAlarmEditor
    RemoteAlarmEditor --> RemoteAlarmStatus
    RecipientDevice --> AlarmRinging
    AlarmRinging --> WakeChallenge
    WakeChallenge --> Celebration
    AlarmRinging --> UnconfirmedState
    Settings --> AlarmSettings
    AlarmSettings --> SleepShield
    AlarmSettings --> TrustedContacts
```

## 4.2 S-020 — Alarm List

**Route:** `/alarms`  
**Entry:** Home alarm card, View alarms, Alarm settings shortcut.

### Sections
- Upcoming.
- Past (optional collapsed section).
- Filter: All / Personal / Remote.

### Alarm row
- Time and date.
- Alarm label.
- Personal or remote badge.
- Repeat indicator if recurring.
- Status.
- Overflow menu.

### Actions
- Tap row: Alarm Details.
- **+ / Add alarm:** Personal Alarm Editor.
- Filter: update displayed list.
- Overflow: Edit, Cancel, or Delete where applicable.
- **Set alarm for a friend:** open Circle/member selector.

### Empty states
- No upcoming alarms: “No alarms scheduled” + **Set an alarm**.
- No remote alarms: “No alarms from friends yet.”
- No past alarms: hide the past section or show a quiet empty message.

### Error state
- Loading error with Retry.
- Local alarms should still be shown if backend sync is unavailable; clearly mark sync status when relevant.

---

## 4.3 S-021 — Personal Alarm Editor

**Route:** `/alarms/new` or `/alarms/{id}/edit`

### Fields
- Time picker.
- Date or start date.
- Label (optional).
- Repeat: Never, Every day, Selected days.
- Time zone (normally inferred; display when needed).
- Wake-up confirmation: Maths challenge / Confirm button.
- Snooze: Off / On (default duration `10` min; presets `5 / 10 / 15` min; max `3` snoozes per wake cycle). Distinct from Follow-Up alarm.
- Follow-up alarm: Off / On.
- Follow-up delay selector if enabled (default `10` min; presets `5 / 10 / 15 / 30` min).
- Sound/vibration options only if included in the implemented alarm design; do not invent a large sound catalogue in the first build.

### Actions
- **Save alarm:** Validate, check local permissions, schedule locally, persist in Room, and sync alarm metadata.
- **Cancel:** Discard changes and return.
- **Delete alarm:** Available only when editing; ask for confirmation.
- **Test sound:** Optional, only if an alarm sound setting is implemented.

### Save behaviour
1. Validate time/date and recurrence.
2. Check whether notification and exact-alarm capabilities are available.
3. If required permission is missing, explain it and offer **Open settings** and **Not now**.
4. If required permission is missing, explain it and offer **Open settings**, **Save with approximate timing** (only when exact-alarm access is off — explicitly consented and badged *Approximate timing*, never *Scheduled*), or **Cancel**.
5. Schedule using AlarmManager (`setAlarmClock` when exact access is granted; `setAndAllowWhileIdle` only for consented approximate fallback).
6. Persist alarm locally.
7. Save/sync the record (local-only in Stage 5).
8. Show success only after local scheduling succeeds.

### Success
- Snackbar: “Alarm scheduled.”
- Navigate to Alarm Details or Alarm List. Recommended: Alarm Details for newly created alarms.

### Errors
- Invalid/past time: inline validation.
- Exact alarm access unavailable: clear permission explanation and settings shortcut.
- Local scheduling exception: “Couldn't schedule this alarm. Try again.”
- Backend sync failure after local schedule: keep the local alarm scheduled, mark sync pending, and retry sync later.
- Duplicate save tap: disable button while saving and use an idempotent operation.

### Empty state
- New form defaults to the next sensible time only if the system provides a clear default; otherwise require explicit time selection.
- Optional label remains blank.

---

## 4.4 S-022 — Alarm Details

**Route:** `/alarms/{id}`

### Content
- Time/date.
- Label.
- Personal or remote origin.
- Repeat schedule.
- Confirmation method.
- Follow-up configuration.
- Current status.
- For remote alarm: sender/recipient display name as permitted.
- Device scheduling state where relevant.

### Actions
- **Edit:** Open editor if user owns the alarm and editing is allowed.
- **Cancel alarm:** Confirm, request cancellation, and update status.
- **Delete from history:** Only for eligible completed/expired records; does not reverse historical events.
- **View Circle:** If relevant and user has access.
- Back to Alarm List.

### Success
- Show updated state after backend/device confirmation.
- For remote cancellation, use “Cancellation requested” until recipient device confirms cancellation.

### Errors
- Not found or no access: unavailable screen.
- Cancellation failure: retain alarm record and show Retry.
- Offline: record cancellation request locally when safe, show “Waiting to sync”; do not claim remote device has cancelled.

---

## 4.5 S-023 — Circle / Member Selector for Remote Alarm

**Route:** `/alarms/choose-recipient`

### Purpose
Choose a recipient who has explicitly authorised the current user to schedule remote alarms.

### UI
- Search Circles/members.
- Circle sections.
- Member name and avatar.
- Permission status.

### Behaviour
- Only members with active remote alarm permission are selectable for immediate scheduling.
- Members without permission show **Not authorised** with a link to view permission status; do not let the sender bypass recipient consent.
- If no eligible members exist, show instructions to ask a friend to enable remote alarm access.

### Actions
- Tap eligible member: Remote Alarm Editor.
- Search: filter locally or remotely.
- Back: return to source screen.

### Empty states
- No Circles: **Create or join a Circle**.
- No eligible recipients: “No friends have authorised you to schedule alarms yet.”
- No search results: “No matching members.”

### Error
- Member permissions fail to load: Retry; do not assume permission is granted.

---

## 4.6 S-024 — Remote Alarm Editor

**Route:** `/alarms/remote/new?recipient={userId}`

### Content
- Recipient identity.
- Time picker.
- Date.
- Label/message (optional).
- Repeat choice; recurring must be available only if recipient has explicitly enabled recurring remote alarms.
- Time zone preview.
- Summary of recipient-specific limits where safe and useful.

### Actions
- **Send alarm request:** Submit to backend.
- **Cancel:** Return without sending.
- Change recipient: Return to selector.

### Validation
- Recipient must still have active permission at submission time.
- Scheduled time must be in allowed horizon.
- Recurring setting must be authorised.
- The selected time must be valid for the recipient's time zone.
- Do not display private recipient settings beyond what they have chosen to disclose.

### Success
- Navigate to Remote Alarm Status.
- Initial status is **Waiting for recipient device**, not Scheduled.

### Errors
- Permission revoked: “This person no longer allows you to schedule alarms.”
- Sleep Shield limit reached: explain that the recipient's limit prevents this request without exposing sensitive settings.
- Invalid time/horizon: inline error.
- Network failure: preserve form and offer Retry.
- Duplicate request: show the existing request status rather than create another alarm.

---

## 4.7 S-025 — Remote Alarm Status

**Route:** `/alarms/{id}/remote-status`

### Content
- Recipient name.
- Requested date/time.
- Current status timeline.
- Status explanation.
- Last update time.

### Required status labels
- **Sending:** Request is being submitted.
- **Waiting for recipient device:** Backend accepted the request; local scheduling is not yet confirmed.
- **Scheduled:** Recipient device confirmed local scheduling.
- **Could not schedule:** Device or permission issue prevented scheduling.
- **Cancellation requested:** Cancellation was sent; device confirmation is pending.
- **Cancelled:** Cancellation was confirmed or the request was cancelled before scheduling.
- **Completed:** Alarm was triggered and processed.
- **Unconfirmed:** Alarm ended without confirmed wake-up.
- **Expired:** Request expired before scheduling.

### Actions
- **Cancel request/alarm:** Starts cancellation flow.
- **Refresh status:** Re-fetch backend status.
- **View recipient:** Open member profile if access is permitted.
- Back to Alarm List.

### Empty state
- No status history yet: show current state and “Waiting for an update.”

### Error
- Offline: show last known state and “Last updated…” with Retry.
- Missing permission/access: show unavailable state.

---

## 4.8 S-026 — Incoming Remote Alarm Information

**Route:** `/alarms/{id}/incoming`  
**Entry:** FCM notification tap or Inbox item. This is informational; the recipient does not approve every alarm again when the sender was pre-authorised.

### Content
- Sender name.
- Alarm time/date.
- Label/message if provided.
- “Scheduled on this device” or a clear failure state.
- Cancel action.

### Actions
- **Cancel this alarm:** Ask for confirmation; cancel local schedule and sync state.
- **View alarm:** Open Alarm Details.
- Back.

### States
- Scheduled.
- Failed to schedule.
- Expired or cancelled.
- Already completed.

### Important behaviour
- Receiving this screen does not itself schedule the alarm; scheduling occurs in the receiver service after validation.
- A notification tap must not create a duplicate alarm.
- If the sender no longer has permission when the device processes the request, reject it.

---

## 4.9 S-027 — Alarm Ringing

**Route:** `/alarm/ringing/{alarmId}`  
**Presentation:** Full-screen alarm activity or OS-compliant alarm notification experience, subject to Android version and permissions.

### UI
- Large time.
- Alarm label.
- Sender name for remote alarms, if appropriate.
- Clear **I'm awake** / **Confirm wake-up** action.
- Clear **Snooze** action (only while enabled and `snooze_count < max_snooze_count`; hidden or disabled once exhausted).
- Clear **Stop alarm** action.
- No distracting navigation or unrelated content.

### Actions
- **Confirm wake-up:** If maths challenge is enabled, open Wake-Up Challenge. If disabled, confirm directly and stop ringing.
- **Snooze:** Stop ringing immediately, cancel the persisted auto-silence timeout, mark the current occurrence `SNOOZED`, increment `snooze_count`, and schedule a separate snooze slot. Snooze does **not** arm Follow-Up.
- **Stop alarm:** Stop ringing immediately and mark as dismissed/unconfirmed unless already confirmed. Opens the 15-minute wake-up confirmation window and arms Follow-Up if enabled.
- Volume keys: Follow Android alarm audio policy; must not accidentally mark confirmation.

### State rules
- Ringing uses a **separately scheduled, persisted auto-silence timeout** (`AlarmManager` `ACTION_RING_TIMEOUT` + Room `auto_silence_at_epoch_ms`, default `15` min) rather than an in-memory timer alone. Auto-silence marks the occurrence `UNCONFIRMED`, **closes that occurrence's confirmation window immediately**, and arms a separate Follow-Up occurrence if enabled.
- Stopping the alarm must always be possible without solving maths.
- Do not award wake-up XP merely for stopping the alarm.
- A valid confirmation stops ringing and cancels any pending snooze or follow-up alarm.
- **Degraded fallback:** When full-screen intent is denied or foreground service startup is blocked, post an audible high-priority notification on `uplift_alarm_fallback_audible` with `Notification.FLAG_INSISTENT` and **Stop alarm** / **Snooze** actions. Because Android stops `FLAG_INSISTENT` repeating audio once the notification is cancelled or its notification window/shade is opened, opening the ringing screen immediately promotes audio to the foreground service (with in-activity playback backup).

### Failure handling
- If confirmation cannot reach the backend, save the confirmation locally and retry sync; show the user that sync is pending.
- Do not keep the alarm ringing solely because the network is unavailable.
- If alarm record is unavailable, allow stopping the alarm and report a safe local error.

---

## 4.10 S-028 — Wake-Up Challenge

**Route:** `/alarm/{id}/challenge`

### UI
- Short supportive prompt: “One quick question to confirm you're awake.”
- Maths question.
- Numeric answer input.
- **Submit answer**
- **Stop alarm** remains accessible.

### Behaviour
- Reduce ringing audio volume to approximately **35%** while the user enters the maths answer; restore full volume immediately if the user navigates back/abandons without solving.
- Generate/select a simple arithmetic challenge.
- Validate answer locally for immediate feedback; persist successful confirmation and sync with backend.
- Wrong answer: show “Not quite. Try again.” and generate another question or allow retry according to the challenge implementation.
- Correct answer: mark confirmed, stop ringing, cancel follow-up alarm, award eligible XP once, and continue to Celebration.

### Actions
- **Submit answer:** Validate.
- **Stop alarm:** Stop ringing; mark unconfirmed.
- No forced timer or endless challenge.

### Error states
- Empty answer: “Enter an answer to continue.”
- Incorrect answer: inline retry state.
- Backend unavailable: store confirmation locally, show “Confirmed on this device. Sync pending.”
- Duplicate submit: idempotent; do not duplicate XP.

### Accessibility
- Large numeric input.
- Support keyboard and accessibility services.
- Do not rely only on colour to indicate correct/incorrect.

---

## 4.11 S-029 — Alarm Stopped / Unconfirmed

**Route:** `/alarm/{id}/unconfirmed`

### Entry
User chose Stop alarm without completing the confirmation action, or the alarm ended without confirmation under the configured policy.

### Content
- “Alarm stopped.”
- “Wake-up wasn't confirmed.”
- Remaining 15-minute confirmation window countdown (omitted if the occurrence was auto-silenced, since auto-silence closes that occurrence's confirmation window immediately).
- Whether a configured follow-up alarm remains scheduled (separate occurrence).
- Follow-up time if applicable.

### Actions
- **I'm awake now:** Open the configured confirmation flow if the confirmation window remains open.
- **View alarm:** Open Alarm Details.
- **Back to Home:** Return Home.

### Success and error behaviour
- If user confirms within the allowed window, update status to confirmed and show Celebration.
- If follow-up is scheduled, display its status.
- If sync fails, show pending sync and retry in background.

### Empty state
- If there is no follow-up, do not show an empty follow-up card.

---

## 4.12 S-030 — Wake-Up Celebration

**Route:** `/celebration/{alarmId}`

### Entry
Only after successful wake-up confirmation.

### Content
- Selected image/GIF/video/audio media.
- Optional audio controls.
- Short positive message.
- Contextual Circle identity if the celebration is Circle-specific.
- Share status only where the user has enabled it.

### Actions
- **Replay:** Replay selected media.
- **Mute / Unmute:** Toggle audio; respect device volume.
- **Done:** Return to Home.
- **Share with Circle:** Only show when the user has enabled sharing and the media is eligible for that Circle.
- No forced social share.

### Success
- Celebration playback begins in-app according to user audio preferences.
- Wake-up event is recorded once.
- Eligible XP is recorded once.
- A permitted Circle activity update may be published.

### Errors
- Media unavailable: show fallback celebration message and **Choose another celebration**.
- Playback failure: provide retry or show static preview.
- Upload/share failure: keep local celebration working and show “Couldn't share this celebration.”
- Backend sync failure: retain local confirmation and retry.

---

# 5. Circles and Members

## 5.1 S-040 — Circle List

**Route:** `/circles`  
**Tab:** Circles.

### Content
- List of Circles the user belongs to.
- Circle avatar/name.
- Member count.
- Recent activity preview.
- Optional unread activity indicator.

### Actions
- Tap Circle: Circle Detail.
- **Create Circle:** Create Circle screen.
- **Join Circle:** Join Circle screen.
- Search Circles: filter only the user's Circles.
- Overflow: Leave Circle only where permitted; confirm before leaving.

### Empty states
- First-time user: “Your people make progress better.” + **Create a Circle** and **Join a Circle**.
- Search no results: “No matching Circles.”

### Errors
- Load failure with Retry.
- If a Circle was deleted or access revoked, remove it from list after refresh and show a neutral message.

---

## 5.2 S-041 — Create Circle

**Route:** `/circles/new`

### Fields
- Circle name — required.
- Description — optional.
- Circle image — optional.

### Actions
- **Create Circle:** Validate and create.
- **Cancel:** Return to Circle List.
- **Choose image:** Launch Photo Picker.
- **Remove image:** Restore default.

### Success
- Create Circle.
- Add creator as owner.
- Open Circle Detail.
- Show invite members prompt.

### Errors
- Empty/too-long name: inline validation.
- Duplicate request: prevent duplicate Circle creation.
- Upload failure: allow Circle creation without image.
- Network failure: preserve fields.

### Empty state
- Name blank; default Circle artwork.

---

## 5.3 S-042 — Join Circle

**Route:** `/circles/join`

### Fields
- Invitation code or invitation link handling.
- If opened from a valid deep link, prefill the invitation.

### Actions
- **Join Circle:** Validate token, expiry, usage and eligibility.
- **Cancel:** Return to Circle List.

### Success
- Create membership.
- Open Circle Detail.
- Show “You've joined [Circle name].”

### Errors
- Invalid code.
- Expired invitation.
- Invitation limit reached.
- Already a member.
- Circle unavailable.
- Network error.

### Security
- Do not disclose private Circle details before the invitation has been validated.

---

## 5.4 S-043 — Circle Detail

**Route:** `/circles/{circleId}`

### Sections
- Circle header: name, image, description.
- Member preview.
- Shared activity feed limited to MVP activity events.
- Shared task lists preview.
- Circle leaderboard preview.
- Quick actions.

### Quick actions
- **Invite members:** Invite flow.
- **View members:** Circle Members.
- **Shared tasks:** Shared Lists filtered to this Circle.
- **Leaderboard:** Circle Leaderboard.
- **Send nudge:** Member selector.
- **Set alarm for member:** Member selector, subject to recipient permission.
- **Circle settings:** Circle Settings for owner/admin.

### Empty states
- No other members: “Invite people to your Circle.”
- No activity: “Your Circle's activity will appear here.”
- No shared lists: “No shared task lists yet.”
- No leaderboard points: show a neutral first-activity prompt.

### Errors
- No access/deleted Circle: unavailable screen.
- Partial section failure: section-level Retry.
- Do not block the whole page if only the activity feed fails.

---

## 5.5 S-044 — Circle Members

**Route:** `/circles/{circleId}/members`

### Content
- Member list.
- Display name and avatar.
- Owner/admin/member role.
- Optional online status is not required and should not be invented.

### Actions
- Tap member: Member Profile.
- **Invite:** Invite flow.
- Owner/admin overflow: change role or remove member where allowed.
- Current user can leave Circle if not owner, or transfer ownership first if owner.

### Empty state
- Circle creator is the only member: show invite CTA.

### Errors
- Member list load error.
- Permission denied for admin action.
- Removed member/deactivated account: display a safe placeholder or omit according to privacy policy.

---

## 5.6 S-045 — Invite Members

**Route:** `/circles/{circleId}/invite`

### UI
- Invitation link/code.
- Expiry and usage details if configured.
- **Copy invite link**
- **Share invite link** using Android Sharesheet.
- **Regenerate link** if permitted.

### Behaviour
- Create high-entropy invitation token.
- Store only token hash server-side.
- Apply expiry and use limits.
- Copy action shows “Invite link copied.”
- Share launches system Sharesheet.
- Revoke/regenerate invalidates the previous token.

### Errors
- Invitation creation failure with Retry.
- Expired/revoked link must show Join Circle error when opened.

---

## 5.7 S-046 — Member Profile (Circle Context)

**Route:** `/circles/{circleId}/members/{userId}`

### Content
- Display name and avatar.
- Shared productivity information only.
- Shared tasks or progress only where visibility permits.
- Circle membership role.

### Actions
- **Set alarm:** Available only if the member has authorised the current user.
- **Send nudge:** Open Send Nudge.
- **View shared progress:** Open permitted activity/leaderboard context.
- **Mute / Block:** Available through overflow and must be confirmed.
- Admin actions: change role/remove member if current user is authorised.

### Empty states
- No shared progress: “No shared activity yet.”
- No alarm permission: show “They haven't enabled remote alarms for you.”

### Error
- Private profile or removed membership: show “This profile isn't available in this Circle.”

---

## 5.8 S-047 — Circle Settings

**Route:** `/circles/{circleId}/settings`

### Controls
- Edit Circle name/description/image (owner/admin as allowed).
- Member management shortcut.
- Invitation management.
- Leave Circle.
- Delete Circle (owner only, with strong confirmation).

### Actions
- **Save changes:** Validate and persist.
- **Leave Circle:** Confirm; explain loss of access to Circle content.
- **Delete Circle:** Confirm with Circle name entry or equivalent deliberate confirmation; explain whether shared records are deleted/retained according to data policy.
- **Manage invites:** Open invite management.

### Errors
- Permission denied.
- Circle updated elsewhere; reload latest version.
- Network failure with unsaved changes retained.

---

# 6. Tasks and Shared Lists

## 6.1 S-050 — Tasks Hub

**Route:** `/tasks`  
**Tab:** Tasks.

### Tabs/segments
- **My Tasks**
- **Shared Lists**

### My Tasks view
- Today / Upcoming / Completed filters.
- Task rows with checkbox, title, due date and priority.
- **Add task** floating/action button.

### Shared Lists view
- Lists the user has explicitly joined.
- Circle label where relevant.
- Pending assignment count.
- **Create shared list** action.

### Actions
- Task checkbox: Complete task; award XP only if backend confirms eligibility.
- Task row: Task Details.
- Add task: Task Editor.
- Shared list row: Shared List Detail.
- Filter: refresh matching content.

### Empty states
- No personal tasks: “Nothing on your list yet.” + **Add task**.
- No shared lists: “No shared lists yet.” + **Create shared list** or **Join through an invite**.
- No tasks today: “You're clear for today.”
- No search/filter results: “No tasks match this filter.”

### Errors
- Personal and shared sections should fail independently.
- If completion fails, restore checkbox to incomplete and show Retry.
- Do not award XP until completion is validated.

---

## 6.2 S-051 — Task Editor

**Route:** `/tasks/new` or `/tasks/{id}/edit`

### Fields
- Task title — required.
- Description — optional.
- Due date/time — optional.
- Priority: Low / Normal / High.
- List type: Personal / Shared (shared requires selecting an authorised list).
- Assignee — optional for shared tasks, limited to list members.
- Reminder — optional.

### Actions
- **Save task:** Validate and save.
- **Cancel:** Discard or return.
- **Delete:** Editing only; confirm.
- **Select list:** Open list selector.
- **Assign to:** Open eligible member selector.

### Validation
- Title required and within configured length.
- Due date must be valid.
- Assignee must be a member of the selected shared list.
- Personal tasks cannot have Circle/list visibility.
- User must have permission to create/edit in the selected list.

### Success
- Save and return to source list.
- Show “Task added” or “Task updated.”
- Do not award completion XP on creation.

### Errors
- Validation errors inline.
- Permission revoked: explain and prevent save.
- Network error: preserve form.
- Reminder permission unavailable: save task without reminder only after telling user the reminder could not be enabled.

---

## 6.3 S-052 — Task Details

**Route:** `/tasks/{taskId}`

### Content
- Title and description.
- Status.
- Due date.
- Priority.
- Creator.
- Assignee, if shared.
- List name and membership context.
- Lightweight task comments for shared lists, if included in the MVP build.

### Actions
- **Mark complete / Reopen:** Update status if authorised.
- **Edit:** Open Task Editor.
- **Delete:** Confirm; only owner/authorised role.
- **Add comment:** If task comments are enabled, submit a short comment.
- **Open list:** Shared List Detail.

### Success
- Completion status updates.
- Eligible XP event recorded once.
- Activity/leaderboard refreshes.
- Reopening a task does not automatically reverse XP unless the backend reward policy explicitly does so.

### Empty states
- No description: omit description section.
- No comments: “No comments yet.”
- No assignee: “Unassigned.”

### Errors
- No access: unavailable.
- Update failure: restore previous state and show Retry.
- Duplicate completion: idempotent; no duplicate XP.

---

## 6.4 S-053 — Shared Lists

**Route:** `/tasks/shared`

### Content
- Shared lists the user has joined.
- List name.
- Circle or group context.
- Member avatars.
- Open task count.

### Actions
- Tap list: Shared List Detail.
- **Create shared list:** Create Shared List.
- Search lists the user can access.
- Overflow: leave list or manage list, depending on role.

### Empty state
- “Collaborate on a goal with your Circle.” + **Create shared list**.
- No search result: “No matching lists.”

### Errors
- Load error with Retry.
- Access revoked: remove from list after refresh and show safe message.

---

## 6.5 S-054 — Create / Edit Shared List

**Route:** `/tasks/shared/new` or `/tasks/shared/{listId}/edit`

### Fields
- List name — required.
- Description — optional.
- Circle association — optional if the product supports a standalone invite-only list; recommended MVP default is to associate the list with one Circle.
- Initial members — selected individually from that Circle.

### Actions
- **Create list:** Save and open Shared List Detail.
- **Manage members:** Open Shared List Members.
- **Cancel:** Discard.
- **Delete list:** Owner only; confirmation required.

### Rules
- Joining the Circle does not automatically join the shared list.
- Only explicitly added list members can access it.
- Removing a user from the Circle should trigger the configured access policy; recommended default: remove their access to Circle-associated shared lists unless list ownership policy says otherwise.
- Owner cannot accidentally delete the list without confirmation.

### Errors
- Invalid name.
- No eligible members.
- Permission denied.
- Network failure with fields retained.

---

## 6.6 S-055 — Shared List Detail

**Route:** `/tasks/shared/{listId}`

### Content
- List name and description.
- Progress count.
- Open and completed tasks.
- Assigned members.
- Member management shortcut if authorised.

### Actions
- **Add task:** Task Editor with list preselected.
- Tap task: Task Details.
- **Members:** Shared List Members.
- **List settings:** Edit list.
- Filter: All / Open / Completed / Assigned to me.
- Complete task: update status and process XP once.

### Empty states
- No tasks: “This list is ready for its first task.” + **Add task**.
- No members beyond owner: invite/add members.
- No results for filter: “No tasks in this view.”

### Errors
- Partial loading failure.
- Access denied.
- Update failure with state rollback and retry.

---

## 6.7 S-056 — Shared List Members

**Route:** `/tasks/shared/{listId}/members`

### Content
- Current list members.
- Role/ownership.
- Add member action if authorised.

### Actions
- **Add members:** Select from eligible Circle members.
- **Remove:** Confirm removal; owner protections apply.
- Back to Shared List Detail.

### Empty state
- Owner is the only member.

### Errors
- User not in parent Circle or no longer eligible.
- Permission denied.
- Concurrent membership change; reload current list.

---

# 7. Nudges and Reminders

## 7.1 S-060 — Nudge Recipient Selector

**Route:** `/nudges/recipient`

### Content
- Circle list.
- Member rows.
- Search.
- Only users the sender can contact through shared Circles.

### Actions
- Tap member: Send Nudge.
- Back: return to originating screen.

### Empty states
- No Circles: prompt Create/Join Circle.
- No members: prompt Invite members.
- No search results.

### Error
- Member list unavailable with Retry.

---

## 7.2 S-061 — Send Nudge

**Route:** `/nudges/new?recipient={userId}`

### UI
- Recipient identity.
- Suggested templates:
  - Drink some water.
  - Start studying.
  - Take a short break.
  - Go for a walk.
  - Prepare for tomorrow.
- Optional short custom message only if enabled for MVP.
- **Send nudge** button.

### Actions
- Select template: populate composer.
- **Send nudge:** Validate anti-spam rules, submit, and return success.
- Cancel/back: discard.

### Success
- “Nudge sent.”
- Add an item to sender's sent nudge history if implemented.
- Recipient receives push/inbox notification according to preferences.

### Errors
- Recipient muted sender or nudges disabled: show a neutral inability-to-send message without disclosing unnecessary private settings.
- Rate limit: “You've sent enough nudges for now. Try again later.”
- Network error: preserve message and retry.
- Recipient no longer accessible: show unavailable.

### Empty state
- No template selected; send disabled until a template or valid custom message is selected.

---

## 7.3 S-062 — Nudge Detail / Response

**Route:** `/nudges/{nudgeId}`

### Content
- Sender.
- Message.
- Sent time.
- Current response status.

### Recipient actions
- **Done:** Record response = done.
- **Later:** Record response = later.
- **Dismiss:** Hide notification without response.

### Sender view
- Show response state if visible to sender.
- Do not imply the sender can force completion.

### States
- Pending.
- Done.
- Later.
- Dismissed/expired.

### Errors
- Already responded: show current response.
- Nudge expired/deleted: show unavailable.
- Network failure: allow safe retry; response action must be idempotent.

---

## 7.4 S-063 — Scheduled Reminders

**Route:** `/reminders`

### Content
- User's scheduled reminders.
- Enabled/paused state.
- Schedule summary.

### Actions
- **Create reminder:** Reminder Editor.
- Toggle enabled/paused.
- Tap row: edit.
- Delete: confirmation.

### Empty state
- “No reminders scheduled.” + **Create reminder**.

### Errors
- Reminder permission/notification unavailable.
- Save failure with Retry.

---

## 7.5 S-064 — Reminder Editor

**Route:** `/reminders/new` or `/reminders/{id}/edit`

### Fields
- Reminder text/template.
- Time.
- Repeat schedule.
- Optional target context: personal reminder or a recipient-controlled nudge schedule if supported.
- Enabled toggle.

### Actions
- **Save reminder:** Validate and save.
- **Cancel:** Discard.
- **Delete:** Confirm.

### Behaviour
- Use lightweight notifications, never full-screen alarm presentation.
- Respect notification settings.
- Explain when system notification permission is disabled.

---

# 8. Activity, Gamification, and Leaderboards

## 8.1 S-070 — Activity Overview

**Route:** `/activity`  
**Tab:** Activity.

### Content
- Current level.
- Total XP.
- XP earned today/this week.
- Current streak.
- Recent achievements.
- Daily challenge.
- Circle leaderboard shortcuts.
- Recent productive events.

### Actions
- **Achievements:** Achievement List.
- **Challenges:** Challenge List.
- **Leaderboards:** Leaderboard Selector.
- Tap XP summary: XP History.
- Tap streak: Streak Details, if detailed view is implemented.

### Empty states
- New user: “Your progress starts with one small win.”
- No achievements: show first achievement preview without claiming it is earned.
- No current streak: “Start a streak today.”
- No events: “Completed activities will appear here.”

### Errors
- Section-level retry.
- Do not show stale totals without a last-updated indicator when data is out of date.

---

## 8.2 S-071 — XP History

**Route:** `/activity/xp`

### Content
- Chronological XP events.
- Activity label.
- Date/time.
- Points earned.
- Optional daily/weekly filter.

### Actions
- Filter period.
- Tap event to open source task/alarm if accessible.
- Back.

### Empty state
- “No XP earned yet. Complete a task or confirm a wake-up to get started.”

### Errors
- Load failure with Retry.
- Deleted/private source: event remains readable as a generic activity label, without exposing private content.

---

## 8.3 S-072 — Achievements

**Route:** `/activity/achievements`

### Content
- Earned achievements.
- Locked achievements and progress only if progress is safe to reveal.
- Categories if useful.

### Actions
- Tap achievement: Achievement Detail.
- Filter: All / Earned / In progress.

### Empty state
- No achievements earned: show available starter achievements and how to earn them.

### Error
- Load failure with Retry.

---

## 8.4 S-073 — Achievement Detail

**Route:** `/activity/achievements/{achievementId}`

### Content
- Name.
- Description.
- Icon.
- Reward.
- Earned date or progress.

### Actions
- **Share achievement:** Optional system share; never auto-post.
- Back.

### States
- Earned.
- In progress.
- Locked.
- Unavailable/retired.

### Errors
- Unknown achievement: unavailable state.

---

## 8.5 S-074 — Daily Challenges

**Route:** `/activity/challenges`

### Content
- Active challenge cards.
- Progress.
- Reward XP.
- Start/participation state.
- End time/date.

### Actions
- Tap challenge: Challenge Detail.
- Filter active/completed, if needed.
- No arbitrary custom challenge creation in MVP unless separately implemented.

### Empty states
- No active challenge: “No challenge right now. Keep working on your daily goals.”
- No completed challenges: introductory helper text.

### Errors
- Load failure with Retry.
- Expired challenge: mark expired and stop progress updates.

---

## 8.6 S-075 — Challenge Detail

**Route:** `/activity/challenges/{challengeId}`

### Content
- Challenge title and description.
- Required activity.
- Progress.
- Reward.
- Start/end timing.
- Circle context if group challenge.

### Actions
- **Join challenge:** Join if participation is optional.
- **View progress:** Open relevant task/activity.
- **Claim reward:** Only if rewards are not automatically credited and backend confirms eligibility.
- Back.

### States
- Not joined.
- Active.
- Completed.
- Expired.
- Reward already credited.

### Errors
- Challenge unavailable.
- Cannot join after start/end rule.
- Duplicate join/reward must be idempotent.

---

## 8.7 S-076 — Leaderboard Selector

**Route:** `/activity/leaderboards`

### Content
- Circles the user belongs to.
- Time period selector: Daily / Weekly.
- Choose Circle.

### Actions
- Tap Circle: Circle Leaderboard.
- Select period.
- Back.

### Empty state
- No Circles: **Create or join a Circle**.
- Circle has no points: show “Be the first to earn points this period.”

### Errors
- Circle no longer accessible.
- Leaderboard unavailable with Retry.

---

## 8.8 S-077 — Circle Leaderboard

**Route:** `/circles/{circleId}/leaderboard`

### Content
- Circle name.
- Daily / Weekly toggle.
- Ranked member list.
- XP in selected period.
- Current user's position, even if not in the visible top section.
- Optional streak indicator.

### Actions
- Toggle Daily/Weekly.
- Tap member: Member Profile.
- **Back to Circle:** Circle Detail.

### Rules
- Rank only by validated, **Circle-attributed XP events** (shared tasks, Circle challenges, and alarms explicitly associated with that Circle). Personal tasks and personal wake-ups contribute to personal XP, not automatically to every Circle leaderboard.
- Use a consistent timezone and period boundary.
- Tie-breaking must be deterministic. Recommended: same XP gets equal rank; stable secondary sort by earliest achievement of that total or user ID for display order. Do not imply a meaningful competitive difference for equal scores.
- Do not expose private task titles or private alarm details.

### Empty states
- No points this period: neutral first-activity state.
- No other members: show current user only.

### Errors
- Load failure with Retry.
- Stale data: display last update time.

---

# 9. Profile, Settings, and Permissions

## 9.1 S-080 — Profile

**Route:** `/profile`  
**Tab:** Profile.

### Content
- Avatar.
- Display name.
- Username.
- Level and total XP.
- Basic summary of streak/achievements.
- Settings entry.
- Account entry.

### Actions
- **Edit profile:** Edit Profile.
- **Settings:** Settings Hub.
- **View achievements:** Achievements.
- **Sign out:** Confirmation dialog.

### Empty state
- Missing optional avatar/bio uses defaults.
- If profile cannot load, show retry and do not expose cached data from another account.

### Errors
- Update/load errors with Retry.

---

## 9.2 S-081 — Edit Profile

**Route:** `/profile/edit`

### Fields
- Display name.
- Username.
- Avatar.
- Optional bio if enabled.

### Actions
- **Save:** Validate and update.
- **Change photo:** Photo Picker.
- **Remove photo:** Reset to default.
- **Cancel:** Discard changes.

### Errors
- Username unavailable.
- Invalid values.
- Upload failed; allow save without a new image.
- Network failure; preserve values.

---

## 9.3 S-082 — Settings Hub

**Route:** `/settings`

### Settings rows
- Alarm and wake-up settings.
- Sleep Shield.
- Trusted alarm contacts.
- Celebration preferences.
- Notification preferences.
- Privacy and sharing.
- Account and security.
- About, Terms, Privacy Policy.

Each row opens a dedicated settings screen. Do not put all controls into one excessively long page.

### Actions
- Tap row: open corresponding screen.
- Back: Profile.

### Error
- Settings are primarily local/backend-backed. If settings fail to load, show retry for the affected section.

---

## 9.4 S-083 — Alarm Settings

**Route:** `/settings/alarms`

### Controls
- Default wake-up confirmation: Maths challenge / Confirm button.
- Default snooze toggle and duration (`5 / 10 / 15` min, default `10` min, max `3` snoozes).
- Follow-up alarm default: On/Off.
- Default follow-up delay (`5 / 10 / 15 / 30` min, default `10` min), if follow-up is enabled.
- Default alarm sound/vibration options only if implemented.
- Exact alarm capability status and **Open Android settings** action.
- Notification permission and alarm channel status and **Open settings** action.
- Full-screen intent access status (Android 14+) and **Open settings** action.
- Battery optimization status and user-initiated **Open battery settings** guidance (`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`).
- Honest Android reliability disclosure: post-unlock `BOOT_COMPLETED` restoration (no Direct Boot mirror in Stage 5 — unlock once after reboot so alarms resume), device powered off, force-stop stopping all alarms until relaunch, revoked permissions/disabled channels, `FLAG_INSISTENT` fallback limitations, and Do Not Disturb behavior.

### Actions
- Change control: save preference.
- **Open Android settings:** Open the specific system settings page when supported.
- Back: Settings Hub.

### States
- Permission available.
- Permission missing.
- Permission denied/restricted.
- Save pending/success/failure.

### Rules
- Do not request system permission automatically on page open.
- Explain why the permission is needed before launching Android settings.
- Provide a path back to the app after the user changes a permission.

---

## 9.5 S-084 — Sleep Shield

**Route:** `/settings/sleep-shield`

### Sections

**A. Master control**
- Toggle: Allow remote alarms.
- When off, reject all new remote alarm requests.

**B. Global limits**
- Maximum remote alarms per day.
- Minimum interval between remote alarms.
- Maximum days into the future.
- Recurring alarms allowed: On/Off.

**C. Quiet windows**
- Enable/disable protected sleep period.
- Start time.
- End time.
- Days of week.

**D. Pending alarms**
- List upcoming remote alarms.
- Cancel individual pending/scheduled alarm where possible.

### Actions
- Toggle/update: validate and save.
- **Save changes:** Save all form changes.
- **Pause all remote alarms:** Immediate protective action with confirmation.
- **Manage trusted contacts:** Trusted Contacts.
- **Cancel pending alarm:** Confirm cancellation.

### Validation
- Daily limit must be within product-defined bounds.
- Minimum interval must be positive and within allowed bounds.
- End time may cross midnight; represent the intended overnight window correctly.
- Quiet-window day selection must be explicit.
- Do not allow negative or nonsensical values.

### Empty states
- No trusted contacts: “No one can schedule alarms for you yet.”
- No pending alarms: “No upcoming remote alarms.”

### Errors
- Save failure retains user's edits.
- Permission update conflict: reload and show current saved values.
- Backend unavailable: do not pretend updated limits are active until saved.

---

## 9.6 S-085 — Trusted Alarm Contacts

**Route:** `/settings/trusted-contacts`

### Content
- People currently authorised to schedule remote alarms for the user.
- Pending/disabled access entries only if the product supports them.
- Add/authorise action through Circle member selection.
- Per-contact limits where included.

### Actions
- **Authorise a person:** Select member and configure their permission.
- Toggle permission on/off.
- **Edit limits:** Per-contact limits.
- **Remove access:** Confirm; revoke immediately on backend.
- Tap contact: Trusted Contact Detail.

### Empty state
- “No trusted contacts yet.” + **Choose someone from a Circle**.

### Rules
- A user must belong to a shared Circle or otherwise have a valid relationship permitted by product policy.
- Authorising a person is explicit and separate from joining the same Circle.
- Revocation blocks future requests immediately server-side.
- Pending alarm cancellations are sent to recipient device where possible.
- UI must explain that a device already offline may not receive cancellation immediately.

### Errors
- Permission save failed.
- Contact left Circle.
- Contact account unavailable.
- Network failure.

---

## 9.7 S-086 — Trusted Contact Detail / Limits

**Route:** `/settings/trusted-contacts/{userId}`

### Content
- Contact identity.
- Permission enabled state.
- Per-contact daily limit.
- Minimum interval override if supported.
- Recurring permission.
- Last relevant alarm activity, only if useful.

### Actions
- Toggle permission.
- Edit limits.
- Remove access.
- Back.

### Success
- Show saved state only after backend confirms.
- Permission revocation updates the UI immediately after successful backend commit.

### Errors
- Contact no longer available.
- Backend update failure.
- If limits inherit global settings, label them as inherited rather than showing false custom values.

---

## 9.8 S-087 — Celebration Settings

**Route:** `/settings/celebrations`

### Content
- Celebration enabled toggle.
- Global default media preview.
- **Choose celebration** action.
- Audio enabled toggle.
- Circle-specific overrides list.
- Add/edit Circle override.

### Actions
- Toggle celebrations on/off.
- Tap preview: Celebration Preview.
- **Choose celebration:** Media Picker.
- **Add Circle override:** Select Circle then Media Picker.
- Tap existing Circle row: Edit override.
- Remove override: Confirmation; falls back to global default.

### Rules
- A Circle override takes precedence over the global default for that Circle.
- If no override exists, use global default.
- If celebrations are disabled globally, no celebration is shown regardless of override.
- User can change preferences at any time.
- A local-only media file cannot be shared to a Circle unless the user explicitly enables sharing and uploads it.

### Empty states
- No global media chosen: built-in default celebration preview and **Choose media**.
- No Circle overrides: “Use your default celebration for every Circle.”

### Errors
- Preference save failure.
- Media unavailable.
- Upload failure; preserve local selection and explain that Circle sharing is unavailable until upload succeeds.

---

## 9.9 S-088 — Celebration Media Picker

**Route:** `/settings/celebrations/picker`

### Sections
- Built-in collection.
- Choose from phone.
- Selected media preview.

### Built-in collection actions
- Filter by category if categories exist.
- Tap item to select.
- **Preview** to inspect before saving.

### Phone media actions
- **Images, GIFs, and videos:** Launch **Android Photo Picker**.
- **Audio files:** Launch **`ACTION_OPEN_DOCUMENT` (`audio/*`)** (Android Photo Picker does not support standalone audio files).
- After selection, validate supported type and size/duration.
- Store a local reference.
- Offer upload/share only if Circle sharing (`share_with_circle`) is explicitly enabled.

### Supported types
- Image.
- GIF.
- Video.
- Audio.

### States
- No selection.
- Loading built-in collection.
- Selected media.
- Unsupported file.
- File too large/long.
- Permission/content access lost.
- Upload pending/success/failure.

### Errors
- Unsupported media: explain supported formats.
- Access lost: ask user to reselect.
- File decode failure: allow another selection.
- Upload error: retry or keep media local.

### Important
Do not request broad device storage permission. Use Android Photo Picker for images/GIFs/videos and `ACTION_OPEN_DOCUMENT` (`audio/*`) for audio.

---

## 9.10 S-089 — Celebration Preview

**Route:** `/settings/celebrations/preview`

### Content
- Selected media.
- Play/pause for video/audio.
- Mute/unmute.
- Context label: Global default or named Circle override.

### Actions
- **Use this celebration:** Save selection and return.
- **Choose another:** Return to Media Picker.
- **Cancel:** Return without changing saved preference.
- **Share with Circle:** If selecting a Circle-specific celebration and user chooses to share it.

### Success
- Saved selection appears on Celebration Settings.
- If cloud upload is necessary, do not mark Circle sharing as active before upload completes.

### Errors
- Playback failure.
- Save failure.
- Upload failure.
- Media becomes unavailable before save.

---

## 9.11 S-090 — Notification Settings

**Route:** `/settings/notifications`

### Controls
- Alarm updates.
- Circle invitations/activity.
- Task assignments and reminders.
- Nudges.
- Celebration updates.
- Sound/vibration preferences where supported.

### Actions
- Toggle category preferences.
- Open Android system notification settings.
- Back.

### Behaviour
- Explain that disabling system notifications may prevent timely updates.
- Alarm execution is not dependent on receiving a push at alarm time once the alarm is locally scheduled.
- Respect both app-level and system-level notification settings.

### Errors
- Save failure.
- System settings unavailable; provide general instructions.

---

## 9.12 S-091 — Privacy and Sharing

**Route:** `/settings/privacy`

### Controls
- Share wake-up status with selected Circles.
- Manage selected Circles.
- Personal task privacy statement (private by default).
- Profile visibility controls if implemented.
- Blocked users list.
- Data export/account deletion entry if provided.

### Actions
- Toggle sharing.
- Choose Circles.
- Unblock user with confirmation.
- Open Account Settings.

### Rules
- No sharing is enabled by implication.
- Leaving a Circle stops future Circle sharing to that Circle.
- Historical activity visibility follows the product's data-retention policy.
- Do not expose personal tasks through Circle activity.

### Empty states
- No selected Circles.
- No blocked users.

### Errors
- Save failure and permission conflict.

---

## 9.13 S-092 — Account and Security

**Route:** `/settings/account`

### Options
- Change password.
- Email/account information.
- Sign out.
- Delete account.

### Actions
- Change password: open password update form.
- Sign out: confirmation.
- Delete account: open Delete Account confirmation.

### Errors
- Reauthentication required.
- Network or auth provider failure.

---

## 9.14 S-093 — Delete Account

**Route:** `/settings/account/delete`

### Content
- Clear explanation of what account deletion means.
- Summary of data that will be deleted or retained under policy.
- Required confirmation step.

### Actions
- **Delete my account:** Require deliberate confirmation; reauthenticate if required.
- **Keep my account:** Return to Account Settings.

### Behaviour
- Revoke sessions/tokens.
- Disable remote alarm permissions.
- Cancel or invalidate pending requests server-side.
- Remove device tokens.
- Delete or anonymise user data according to the documented retention policy.
- Handle Circle ownership transfer or deletion policy explicitly.
- Do not report success until backend confirms deletion request completion.

### Errors
- Reauthentication required.
- Deletion request failed; keep account active and show retry.
- If deletion is asynchronous, clearly display request status and do not claim all data has already been erased.

---

## 9.15 S-094 — About and Legal

**Route:** `/settings/about`

### Content
- App version.
- Terms of Service.
- Privacy Policy.
- Open-source notices, if required.
- Support/contact option only when a real support destination is configured.

### Actions
- Open legal documents.
- Copy app version/diagnostic ID if implemented.
- Back.

### Error
- Legal page unavailable: retry or open externally.

---

# 10. System Permission Flows

## 10.1 Permission design principles

- Explain the reason before requesting a system permission.
- Request permission in context, not during the first launch unless essential.
- Never imply that a permission guarantees perfect alarm delivery.
- If denied, keep non-dependent app features usable.
- Provide a Settings shortcut when a permission can be changed only in Android settings.
- Do not repeatedly prompt after a user has declined. Show a persistent status and let the user initiate the request again.

## 10.2 Notification permission flow

Trigger: User creates their first alarm, enables nudges, or turns on reminders.

1. Show in-app explanation: “Allow notifications so Uplift can show alarm updates, reminders, and Circle activity.”
2. User taps **Continue**.
3. Launch the Android notification permission prompt where applicable.
4. If granted, show enabled state.
5. If denied, show a non-blocking explanation and **Open settings** action.
6. Allow the user to continue using features that do not require notifications.

## 10.3 Exact-alarm access flow

Trigger: User saves an alarm that requires exact scheduling and exact-alarm capability is unavailable.

1. Show explanation that Android requires special alarm access for exact scheduling on supported versions.
2. State that device settings and manufacturer restrictions may still affect delivery.
3. **Open settings** launches the relevant Android settings page if available.
4. On return, re-check capability.
5. If granted, continue scheduling.
6. If not granted, explain the alarm cannot be confirmed as exactly scheduled and offer a safe alternative or cancel.

Do not mark an alarm as successfully scheduled if the chosen scheduling mode does not meet the app's promised precision.

## 10.4 Photo Picker flow

Trigger: User selects an avatar, Circle image, or celebration media.

1. Tap **Choose from phone**.
2. Launch Android Photo Picker.
3. User selects media.
4. App validates type and size.
5. Store a scoped URI or copy as required by the implementation.
6. If persistent access is needed and supported, take persistable permission.
7. No broad storage permission is requested.

## 10.5 Permission-denied settings state

Every feature that depends on a denied permission must show:
- Which capability is unavailable.
- Why it matters.
- Whether the feature can still work in reduced mode.
- A user-initiated **Open settings** action.
- No repeated forced dialog.

---

# 11. Cross-Feature End-to-End User Journeys

## 11.1 Journey A — New User Creates Account and First Circle

1. Open app → Splash.
2. No session → Welcome.
3. Tap Create account → Sign Up.
4. Submit email/password → Verify Email if enabled.
5. Verify → Profile Setup.
6. Save name/username → Onboarding Overview.
7. Get started → Setup Checklist.
8. Tap Create Circle → Create Circle.
9. Enter name → Create.
10. Circle Detail opens.
11. Tap Invite → Invite Members.
12. Copy/share link.
13. User returns to Home or Circle Detail.

**Success criteria:** Account exists, profile is complete, Circle is created, creator is owner, invitation is usable.

## 11.2 Journey B — User Schedules a Personal Alarm

1. Home → Set alarm.
2. Personal Alarm Editor.
3. Select time/date/repeat.
4. Save.
5. If permission is missing, show explanation and system settings action.
6. Re-check permission.
7. Schedule locally.
8. Persist in Room and sync metadata.
9. Show Alarm Details with Scheduled status.

**Failure path:** If local scheduling fails, show failure; do not show success.

## 11.3 Journey C — User Authorises a Friend to Schedule Remote Alarms

1. Profile → Settings.
2. Open Sleep Shield or Trusted Alarm Contacts.
3. Tap Authorise a person.
4. Select a Circle member.
5. Configure per-contact permission and limits.
6. Confirm authorisation.
7. Backend saves permission.
8. Contact appears as authorised.

**Success criteria:** Sender may now create remote requests under these limits. Circle membership alone is not sufficient.

## 11.4 Journey D — Friend Schedules a Remote Alarm

1. Sender opens Home or Circle.
2. Tap Ask a friend to wake me / Set alarm for member.
3. Select an authorised recipient.
4. Set date/time.
5. Send request.
6. Backend validates permission and Sleep Shield.
7. FCM delivers request.
8. Recipient device validates and schedules locally.
9. Recipient device confirms to backend.
10. Sender sees Scheduled status.

**Failure paths:**
- Recipient permission missing/revoked → reject.
- Sleep Shield blocks request → reject with safe reason.
- FCM/device unavailable → remain Waiting until expiry; then Expired or Could not schedule.
- Exact alarm capability unavailable → recipient device reports Could not schedule or a clearly defined reduced-precision state. Do not falsely claim exact scheduling.

## 11.5 Journey E — Recipient Confirms Wake-Up

1. Local alarm triggers.
2. Alarm Ringing screen opens.
3. User taps Confirm wake-up.
4. Maths challenge appears.
5. Correct answer → stop alarm and record confirmation.
6. Cancel follow-up alarm.
7. Award eligible XP once.
8. Open Celebration.
9. Show configured global or Circle-specific media.
10. Publish only permitted wake-up status to selected Circles.
11. Return to Home.

## 11.6 Journey F — Recipient Stops Alarm Without Confirmation

1. Alarm rings.
2. User taps Stop alarm.
3. Ringing stops immediately.
4. Status becomes Unconfirmed.
5. If follow-up is configured, show its scheduled state.
6. No confirmed wake-up XP is awarded.
7. User may confirm later only if the confirmation window/policy allows it.

## 11.7 Journey G — User Configures Personal Celebration

1. Profile → Settings → Celebration Preferences.
2. Tap Choose celebration.
3. Select Built-in Collection or Choose from Phone.
4. Preview selected item.
5. Configure audio.
6. Tap Use this celebration.
7. Global default saves.
8. Optionally add Circle-specific override.
9. Future confirmed wake-ups use the selected media.

## 11.8 Journey H — User Completes a Shared Task

1. Tasks → Shared Lists.
2. Open a list.
3. Open assigned task or tap its checkbox.
4. Completion is submitted.
5. Backend validates list membership and task state.
6. Task status updates.
7. Eligible XP event is created once.
8. Activity and Circle leaderboard refresh.

## 11.9 Journey I — User Sends and Responds to a Nudge

1. Circle Detail → Send nudge.
2. Select member.
3. Choose template.
4. Send.
5. Recipient receives notification/inbox item.
6. Recipient opens Nudge Detail.
7. Tap Done or Later.
8. Response is saved and optionally visible to sender.

---

# 12. Global UI States and Interaction Standards

## 12.1 Loading states

Use:
- Skeleton rows/cards for content lists.
- Inline progress for form submission.
- Full-screen loading only for bootstrap or essential screen access checks.

Do not show a blank screen while loading. Prevent duplicate submissions.

## 12.2 Empty states

Every data-driven screen must define:
- What is empty.
- Why it might be empty.
- One relevant next action.
- No fake sample activity presented as real user data.

Empty states should be encouraging, concise, and non-judgmental.

## 12.3 Error states

Errors must be:
- Placed near the affected content.
- Written in user-understandable language.
- Actionable when possible.
- Safe: no stack traces, SQL errors, tokens, or sensitive information.
- Recoverable: preserve form input and previously loaded sections.

Use page-level error only when the screen cannot function without the failed request.

## 12.4 Success states

- Use concise snackbar or inline status.
- Update content immediately when safe.
- Do not claim a remote operation succeeded until the responsible device/backend confirms it.
- For optimistic updates, provide rollback if the backend rejects the change.
- Avoid success dialogs for simple checkbox changes.

## 12.5 Form behaviour

- Required fields must be marked.
- Validate on submit and use field-level feedback.
- Disable submit during in-flight requests.
- Preserve form input on network error.
- Confirm navigation away from dirty forms.
- Avoid clearing forms until the operation succeeds.

## 12.6 Destructive actions

Require confirmation for:
- Delete account.
- Delete Circle.
- Leave Circle where loss of access is significant.
- Remove a Circle member.
- Revoke trusted alarm contact.
- Cancel a scheduled remote alarm.
- Delete a task/list.
- Remove a Circle celebration override only if the user could mistake it for deleting the underlying media.

Confirmation dialog must state the consequence and provide a safe cancel option.

## 12.7 Accessibility and responsive layout

- Support Android font scaling.
- Provide content descriptions for icons and media controls.
- Keep touch targets comfortably sized.
- Do not use colour as the only state indicator.
- Ensure alarm controls are large and separated to prevent accidental taps.
- Support dark and light system themes unless a brand decision specifies otherwise.
- Use scrollable layouts on smaller devices.
- Respect system back behaviour and edge-to-edge insets.

---

# 13. Route and Screen Inventory

This inventory is the implementation checklist. Route names are proposed; route arguments should use stable IDs rather than display names.

| ID | Screen | Route | Priority |
|---|---|---|---|
| S-001 | Splash / Bootstrap | `/splash` | MUST |
| S-002 | Welcome | `/welcome` | MUST |
| S-003 | Login | `/login` | MUST |
| S-004 | Sign Up | `/signup` | MUST |
| S-005 | Forgot Password | `/forgot-password` | MUST |
| S-006 | Verify Email | `/verify-email` | Conditional |
| S-007 | Profile Setup | `/onboarding/profile` | MUST |
| S-008 | Onboarding Overview | `/onboarding` | MUST |
| S-009 | Setup Checklist | `/onboarding/setup` | SHOULD |
| S-010 | Home | `/home` | MUST |
| S-011 | Inbox | `/inbox` | SHOULD |
| S-020 | Alarm List | `/alarms` | MUST |
| S-021 | Personal Alarm Editor | `/alarms/new`, `/alarms/{id}/edit` | MUST |
| S-022 | Alarm Details | `/alarms/{id}` | MUST |
| S-023 | Remote Alarm Recipient Selector | `/alarms/choose-recipient` | MUST |
| S-024 | Remote Alarm Editor | `/alarms/remote/new` | MUST |
| S-025 | Remote Alarm Status | `/alarms/{id}/remote-status` | MUST |
| S-026 | Incoming Remote Alarm Information | `/alarms/{id}/incoming` | MUST |
| S-027 | Alarm Ringing | `/alarm/ringing/{id}` | MUST |
| S-028 | Wake-Up Challenge | `/alarm/{id}/challenge` | MUST |
| S-029 | Alarm Stopped / Unconfirmed | `/alarm/{id}/unconfirmed` | MUST |
| S-030 | Wake-Up Celebration | `/celebration/{id}` | MUST |
| S-040 | Circle List | `/circles` | MUST |
| S-041 | Create Circle | `/circles/new` | MUST |
| S-042 | Join Circle | `/circles/join` | MUST |
| S-043 | Circle Detail | `/circles/{id}` | MUST |
| S-044 | Circle Members | `/circles/{id}/members` | MUST |
| S-045 | Invite Members | `/circles/{id}/invite` | MUST |
| S-046 | Member Profile | `/circles/{id}/members/{userId}` | MUST |
| S-047 | Circle Settings | `/circles/{id}/settings` | SHOULD |
| S-050 | Tasks Hub | `/tasks` | MUST |
| S-051 | Task Editor | `/tasks/new`, `/tasks/{id}/edit` | MUST |
| S-052 | Task Details | `/tasks/{id}` | MUST |
| S-053 | Shared Lists | `/tasks/shared` | MUST |
| S-054 | Create/Edit Shared List | `/tasks/shared/new` | MUST |
| S-055 | Shared List Detail | `/tasks/shared/{id}` | MUST |
| S-056 | Shared List Members | `/tasks/shared/{id}/members` | MUST |
| S-060 | Nudge Recipient Selector | `/nudges/recipient` | MUST |
| S-061 | Send Nudge | `/nudges/new` | MUST |
| S-062 | Nudge Detail / Response | `/nudges/{id}` | MUST |
| S-063 | Scheduled Reminders | `/reminders` | SHOULD |
| S-064 | Reminder Editor | `/reminders/new` | SHOULD |
| S-070 | Activity Overview | `/activity` | MUST |
| S-071 | XP History | `/activity/xp` | SHOULD |
| S-072 | Achievements | `/activity/achievements` | MUST |
| S-073 | Achievement Detail | `/activity/achievements/{id}` | SHOULD |
| S-074 | Daily Challenges | `/activity/challenges` | MUST |
| S-075 | Challenge Detail | `/activity/challenges/{id}` | SHOULD |
| S-076 | Leaderboard Selector | `/activity/leaderboards` | MUST |
| S-077 | Circle Leaderboard | `/circles/{id}/leaderboard` | MUST |
| S-080 | Profile | `/profile` | MUST |
| S-081 | Edit Profile | `/profile/edit` | MUST |
| S-082 | Settings Hub | `/settings` | MUST |
| S-083 | Alarm Settings | `/settings/alarms` | MUST |
| S-084 | Sleep Shield | `/settings/sleep-shield` | MUST |
| S-085 | Trusted Alarm Contacts | `/settings/trusted-contacts` | MUST |
| S-086 | Trusted Contact Detail | `/settings/trusted-contacts/{id}` | SHOULD |
| S-087 | Celebration Settings | `/settings/celebrations` | MUST |
| S-088 | Celebration Media Picker | `/settings/celebrations/picker` | MUST |
| S-089 | Celebration Preview | `/settings/celebrations/preview` | MUST |
| S-090 | Notification Settings | `/settings/notifications` | MUST |
| S-091 | Privacy and Sharing | `/settings/privacy` | MUST |
| S-092 | Account and Security | `/settings/account` | MUST |
| S-093 | Delete Account | `/settings/account/delete` | MUST |
| S-094 | About and Legal | `/settings/about` | SHOULD |

**Priority legend:** MUST = required to satisfy MVP flows; SHOULD = include where practical and do not let it delay core alarm, Circle, task, or privacy functionality.

---

# 14. Features Explicitly Excluded from the Screen Build

Do not create screens or placeholder navigation for these in Version 1 unless product scope changes:

- Full real-time group chat.
- Shared calendar.
- AI productivity assistant.
- Global leaderboard.
- Public social feed.
- Public user discovery/followers.
- iOS-specific UI.
- Advanced analytics dashboards.
- Google Calendar integration.
- Contacts scraping or automatic friend discovery.
- Location tracking.
- Microphone monitoring.
- Accessibility-service-based alarm control.

Do not create dead buttons for excluded features. If a future feature is mentioned in marketing or onboarding, label it as unavailable only if there is a real product decision to surface it.

---

# 15. Build Instructions for an AI Coding Agent

## 15.1 Implementation order

Build in this sequence to avoid creating screens that depend on missing foundations:

1. App shell, theme, navigation, bootstrap.
2. Authentication and profile setup.
3. Home with real loading/empty/error states.
4. Circles: list, create, join, detail, members, invitations.
5. Alarm foundation: local personal alarm, permission handling, list/details.
6. Remote alarm permissions and Sleep Shield.
7. Remote alarm request and recipient-device scheduling.
8. Ringing, confirmation, unconfirmed, and celebration flows.
9. Personal tasks and shared lists.
10. Nudges and reminders.
11. XP, achievements, challenges, and Circle leaderboard.
12. Profile, settings, privacy, and account deletion.
13. End-to-end tests and beta hardening.

## 15.2 Required implementation discipline

- Use the screen IDs in this document in code comments or screen documentation.
- Use stable route IDs, not display strings, as route arguments.
- Keep UI state in ViewModels; do not put business logic in Composables.
- Use repositories for backend/local data access.
- Keep alarm execution logic in platform-specific classes, not screen Composables.
- Make all submit and state-changing actions idempotent where duplicate calls are possible.
- Do not hardcode success responses.
- Do not use fake/demo data in production screens.
- Every network-backed screen must implement loading, success, empty, and error states.
- Every form must implement validation, disabled/in-flight submit behaviour, and input preservation on recoverable errors.
- Every permission-dependent flow must implement granted, denied, and settings-return states.
- All permission checks and sensitive authorisation decisions must be enforced by the backend as well as the UI.
- Keep private tasks and Circle data protected by database RLS.
- Never embed service-role credentials or FCM server keys in the Android app.
- Add tests for alarm state transitions, Sleep Shield rules, duplicate requests, and XP deduplication.

## 15.3 Definition of Done for a screen

A screen is not complete merely because its UI renders. It is complete only when:

1. Its route and all entry points work.
2. All controls have implemented behaviour.
3. Back navigation behaves correctly.
4. Loading state is implemented.
5. Empty state is implemented where data may be absent.
6. Error state and retry behaviour are implemented.
7. Form validation is implemented where relevant.
8. Permissions are handled where relevant.
9. Access control is enforced.
10. Success state reflects confirmed backend/device state.
11. Accessibility labels and touch targets are present.
12. Unit/integration/UI tests cover its important paths.

## 15.4 Do not guess these unresolved product/engineering values

The following values must come from a single app configuration or explicit product decision, not scattered hardcoded values:

- Minimum/maximum allowed alarm scheduling horizon.
- Daily and per-contact remote alarm quotas.
- Minimum interval between remote alarms.
- Default quiet hours.
- Follow-up alarm delay options.
- Alarm request expiry.
- Confirmation window after stopping an alarm.
- Media file size and duration limits.
- Task title/description maximum lengths.
- XP rewards and anti-abuse caps.
- Challenge definitions and challenge period boundaries.
- Data retention and account deletion rules.

Until final values are agreed, put them in central configuration with clearly labelled development defaults.

**Approved provisional development defaults (centralised in `AppConfig` and mirrored server-side):**
- Incoming remote alarms per day: `3`
- Minimum interval between remote alarms: `30 minutes`
- Maximum scheduling horizon: `7 days`
- Minimum remote alarm lead time: `5 minutes`
- Wake-up confirmation window: `15 minutes`
- Celebration media upload max size: `15 MB`
- Video duration max: `15 seconds`
- Basic text comments on shared tasks: **enabled in Version 1** (attachments and advanced discussion features deferred)
- **Alarm request expiry policy:** Standard horizon (`leadTime >= 45 min`): `min(now + 24h, scheduled_at - 30 min)`. Short horizon (`5 min <= leadTime < 45 min`): `min(now + 15 min, scheduled_at - 2 min)`. See `docs/TRD.md` §8.3.

---

# 16. Final UX Principles

Every Uplift screen should reinforce these principles:

1. **Encouragement over guilt:** Missed alarms and unfinished tasks must not shame the user.
2. **Consent before control:** Remote alarm access is opt-in and revocable.
3. **Private by default:** Joining a Circle does not expose private tasks or all personal activity.
4. **Clear system status:** Distinguish request sent, device received, alarm scheduled, alarm triggered, and wake-up confirmed.
5. **One obvious primary action:** Avoid crowded screens and ambiguous buttons.
6. **Safe alarm controls:** A user can always stop a ringing alarm without solving a challenge.
7. **No false success:** Never report a remote alarm as scheduled until the recipient device confirms it.
8. **Graceful offline behaviour:** Preserve local alarm operation and unsent form data wherever possible.
9. **Simple MVP:** Do not add screens for deferred features.
10. **User-controlled celebration:** Users choose media, audio, and sharing preferences before the alarm occurs.

**Product promise:** Uplift helps people grow together and get things done, while keeping control, privacy, and safety in the hands of each user.

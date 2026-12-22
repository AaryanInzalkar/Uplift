
# UPLIFT
# Implementation Plan

**Project Name:** Uplift  
**Tagline:** Grow Together. Get Things Done.  
**Platform:** Android (First Release)  
**Frontend:** Kotlin + Jetpack Compose  
**Backend:** Supabase  
**Database:** PostgreSQL (Supabase)  
**Push Notifications:** Firebase Cloud Messaging (FCM)  
**Local Alarm Management:** Android AlarmManager  
**Local Storage:** Room Database  
**Version:** 1.0  
**Document Type:** Software Implementation Plan  

---

# 1. Project Overview

Uplift is a social productivity application designed to help friends stay consistent, productive, and accountable together.

Users can create trusted groups called Circles, set shared alarms, manage personal and collaborative tasks, send motivational nudges, celebrate successful wake-ups, and compete through productivity-based leaderboards.

The application will initially be developed for Android using Kotlin and Jetpack Compose, with Supabase providing backend services.

The implementation will follow a modular, phased approach. Each phase must produce a working and testable deliverable before the next phase begins.

## 1.1 Development Principles

1. Build the application incrementally rather than implementing every feature simultaneously.
2. Prioritize reliability and security for the shared alarm system.
3. Keep personal user data private by default.
4. Use server-side authorization for sensitive operations.
5. Keep the Android application responsive and functional under poor network conditions.
6. Avoid unnecessary infrastructure and paid services during development.
7. Maintain clean, modular, maintainable code.
8. Test every major feature on real Android devices.
9. Use AI coding tools to accelerate development without blindly accepting generated code.
10. Maintain documentation throughout development.

---

# 2. Phase 1: Project Setup and Development Environment

## Objective

Establish the development environment, create the Android project, configure version control, and prepare the application architecture.

## 2.1 Development Environment

Install and configure:

- Android Studio
- Kotlin
- Android SDK
- Jetpack Compose
- Android Emulator
- Git
- GitHub
- Visual Studio Code (optional, for editing and documentation)

Configure a physical Android device for USB debugging.

## 2.2 Create the Android Project

Create a native Android project with:

- Project Name: Uplift
- Language: Kotlin
- UI Framework: Jetpack Compose
- Minimum Android SDK: `minSdk = 26` (Android 8.0)
- Compile & Target Android SDK: `compileSdk = 36`, `targetSdk = 36`
- Exact alarm permission: Use `SCHEDULE_EXACT_ALARM` only (do not use `USE_EXACT_ALARM` without a separate Google Play policy eligibility review)
- Application ID: com.uplift.app

Configure:

- Gradle dependencies
- Kotlin compiler
- Compose configuration
- Build variants
- App theme
- App icons and launch screen placeholders

## 2.3 GitHub Repository

Create a GitHub repository named:

`Uplift`

Configure:

- Main branch
- Development branch
- Feature branches
- `.gitignore`
- README.md
- Initial project documentation

Suggested branch structure:

- `main` — stable releases
- `develop` — integration branch
- `feature/authentication`
- `feature/circles`
- `feature/alarms`
- `feature/tasks`
- `feature/celebrations`
- `feature/leaderboard`

## 2.4 Initial Project Structure

Create a modular structure:

```text
Uplift/
│
├── app/
│   └── src/main/
│       ├── java/com/uplift/app/
│       │
│       ├── core/
│       │   ├── network/
│       │   ├── database/
│       │   ├── notifications/
│       │   ├── permissions/
│       │   ├── utils/
│       │   └── ui/
│       │
│       ├── data/
│       │   ├── models/
│       │   ├── repository/
│       │   └── remote/
│       │
│       ├── features/
│       │   ├── auth/
│       │   ├── home/
│       │   ├── profile/
│       │   ├── circles/
│       │   ├── alarms/
│       │   ├── tasks/
│       │   ├── nudges/
│       │   ├── celebrations/
│       │   ├── leaderboard/
│       │   └── settings/
│       │
│       ├── navigation/
│       └── MainActivity.kt
│
├── docs/
│   ├── PRD.md
│   ├── TRD.md
│   ├── APP_FLOW.md
│   ├── UI_UX_BRIEF.md
│   ├── DATABASE_SCHEMA.md
│   └── IMPLEMENTATION_PLAN.md
│
├── README.md
└── .gitignore
```

The structure can evolve as the application grows, but feature-specific code should remain separated.

## Deliverables

- Working Android Studio project.
- GitHub repository.
- Configured Kotlin and Compose environment.
- Initial project architecture.
- Basic application launch screen.
- README and project documentation.
- Successful debug APK build.

## Completion Criteria

The application must build and launch successfully on an Android emulator and at least one physical Android device.

---

# 3. Phase 2: UI Foundation and Design System

## Objective

Implement the visual foundation of Uplift before developing complex application features.

## 3.1 Theme Implementation

Implement the finalized UI/UX design brief.

Create:

- Primary color palette.
- Secondary color palette.
- Typography system.
- Background styles.
- Button styles.
- Card styles.
- Input field styles.
- Icons.
- Spacing system.
- Corner radius system.
- Loading indicators.
- Error and success components.

Support dark and light themes if included in the approved design.

## 3.2 Reusable Components

Develop reusable Compose components:

- PrimaryButton
- SecondaryButton
- TextInput
- PasswordInput
- ProfileAvatar
- CircleCard
- TaskCard
- AlarmCard
- LeaderboardItem
- BottomNavigationBar
- TopAppBar
- ConfirmationDialog
- LoadingScreen
- EmptyState
- ErrorState
- PermissionExplanationDialog

## 3.3 Navigation

Implement navigation using Jetpack Compose Navigation.

Create the main navigation structure:

- Home
- Circles
- Tasks
- Activity
- Profile

Leaderboards are accessed from Activity and Circle Detail. Additional screens should be accessible through the appropriate feature sections.

## Deliverables

- Functional design system.
- Reusable UI components.
- Main navigation structure.
- Basic screen layouts.
- Theme configuration.

## Completion Criteria

All main screens should be navigable, visually consistent, and responsive to different Android screen sizes.

At this stage, screens may use temporary mock data.

---

# 4. Phase 3: Backend and Database Foundation

## Objective

Set up Supabase and implement the database structure, security policies, and backend communication layer.

This phase establishes the data foundation for all application features.

## 4.1 Supabase Project Setup

Create a Supabase project.

Configure:

- PostgreSQL database.
- Supabase Authentication.
- Supabase Storage.
- Supabase Realtime.
- Supabase Edge Functions.
- Row Level Security (RLS).

Store project configuration securely.

The Supabase publishable key may be included in the Android application, but privileged service-role credentials must never be included in the client.

## 4.2 Database Implementation

Create the database tables according to the finalized backend schema.

Expected table groups include:

### User Management

- profiles
- user_settings
- device_tokens

### Circle Management

- circles
- circle_members
- circle_invitations

### Alarm Management

- alarms
- alarm_requests
- alarm_permissions
- alarm_confirmations

### Task Management

- tasks
- task_members
- task_comments

### Nudges and Reminders

- nudges
- reminders

### Celebrations

- celebration_preferences
- celebration_media

### Gamification

- user_points
- point_transactions
- achievements
- user_achievements
- challenges
- challenge_participants

The final table list and columns must follow the approved database schema. Do not create duplicate or conflicting tables just to match this illustrative grouping.

## 4.3 Relationships and Constraints

Implement:

- Primary keys.
- Foreign keys.
- Unique constraints.
- NOT NULL constraints.
- Appropriate CHECK constraints.
- Cascading or restricted deletion rules.
- Timestamps.
- Required indexes.

Use UUIDs for application-level entity identifiers where appropriate.

## 4.4 Row Level Security

Implement RLS policies for all user-facing tables.

Examples:

- Users can access and update their own profiles.
- Circle members can access permitted Circle information.
- Only authorized Circle members can view shared tasks.
- Personal tasks remain private.
- Users can only manage their own celebration preferences.
- Alarm requests can only be created by authorized senders.
- Users cannot modify their own XP transactions directly.
- Circle administrators can manage Circle membership according to their permissions.

All sensitive operations must also be validated server-side.

## 4.5 Backend Functions

Create Supabase Edge Functions for sensitive operations.

Initial functions:

- Create Circle.
- Send Circle invitation.
- Accept invitation.
- Request remote alarm.
- Validate remote alarm permissions.
- Process alarm confirmation.
- Cancel remote alarm.
- Send nudge.
- Award XP.
- Complete challenge.

Do not trust client-submitted XP values, alarm permissions, or Circle roles.

## 4.6 Android Backend Integration

Implement:

- Supabase client initialization.
- Authentication integration.
- Repository pattern.
- API error handling.
- Network state handling.
- Session persistence.
- Data models and serialization.

## Deliverables

- Supabase project.
- Database migrations.
- Tables and relationships.
- RLS policies.
- Backend Edge Functions.
- Android-to-Supabase connection.
- Initial repository and data layers.

## Completion Criteria

The application must securely connect to Supabase and perform basic database operations while respecting user permissions.

---

# 5. Phase 4: Authentication and User Profiles

## Objective

Implement secure account creation, login, session management, and user profile functionality.

## 5.1 Registration

Implement two-step registration (matching `docs/APP_FLOW.md` and `docs/DATABASE_SCHEMA.md`).

**Step 1 — Sign Up:**
- Email.
- Password.
- Confirm password.
- Terms and Privacy Policy agreement.

**Step 2 — Profile Setup (after account creation / email verification):**
- Display name.
- Username.
- Optional profile photo.

Validate:

- Email format.
- Password requirements.
- Username availability.
- Required fields.

Implement email verification if enabled in the authentication configuration.

## 5.2 Login

Implement:

- Email and password login.
- Authentication error messages.
- Password visibility toggle.
- Forgot password.
- Password reset.
- Session persistence.

## 5.3 User Profiles

Allow users to:

- View their profile.
- Edit their name.
- Change their username.
- Add a profile picture.
- View their XP.
- View their level.
- View their streaks.
- View their achievements.

## 5.4 Account Management

Implement:

- Logout.
- Account deletion request.
- Profile update.
- Password reset.
- Session expiration handling.

Account deletion must also account for associated user data, shared content, and retention requirements.

## Deliverables

- Registration screen.
- Login screen.
- Password recovery flow.
- User profile screen.
- Session management.
- Profile editing.
- Authentication error handling.

## Completion Criteria

A user must be able to register, log in, remain authenticated across app restarts, update their profile, and log out securely.

---

# 6. Phase 5: Circles and Social Foundation

## Objective

Implement the core social structure of Uplift.

Circles are trusted groups where users can interact and participate in shared productivity activities.

## 6.1 Circle Creation

Allow users to:

- Create a Circle.
- Enter a Circle name.
- Add a description.
- Select a Circle image.
- Configure basic Circle settings.

The creator becomes the Circle owner.

## 6.2 Circle Invitations

Implement:

- Invite users.
- Generate invitation links or codes.
- Accept invitations.
- Reject invitations.
- Revoke pending invitations.
- Handle expired invitations.

Invitation links must be validated by the backend.

## 6.3 Circle Membership

Implement:

- Circle member list.
- Member profiles.
- Owner permissions.
- Admin permissions.
- Member permissions.
- Remove member.
- Leave Circle.
- Transfer ownership.

## 6.4 Circle Dashboard

Display:

- Circle members.
- Shared alarms.
- Shared tasks.
- Recent activity.
- Circle productivity statistics.
- Circle leaderboard.

## 6.5 Circle Privacy

Implement:

- Private Circle membership.
- Permission-based access.
- Invitation restrictions.
- Membership validation.
- Data isolation between Circles.

Joining a Circle must never automatically expose a user's private tasks or personal information.

## Deliverables

- Circle creation.
- Circle dashboard.
- Invitation system.
- Membership management.
- Role-based permissions.
- Circle privacy controls.

## Completion Criteria

Users must be able to create Circles, invite friends, join Circles, and access only the information permitted by their membership.

---

# 7. Phase 6: Shared Alarm System

## Objective

Implement Uplift's most important and technically sensitive feature: shared remote alarms.

The alarm system must be reliable, permission-based, and resistant to misuse.

## 7.1 Local Alarm Engine

Before implementing remote alarms, develop a reliable local alarm system.

Implement:

- Create alarm.
- Edit alarm.
- Delete alarm.
- Enable or disable alarm.
- One-time alarms.
- Recurring alarms.
- Alarm time selection.
- Alarm notification.
- Alarm dismissal.

Use Android AlarmManager for actual local alarm scheduling.

Use BroadcastReceiver to handle alarm events.

Use Room to maintain local alarm state.

## 7.2 Android Permissions

Handle:

- Notification permission.
- Exact alarm scheduling permission where required.
- Full-screen intent restrictions where applicable.
- Battery optimization limitations.
- Do Not Disturb behavior.

Explain why permissions are needed before requesting them.

Never assume that a permission has been granted.

## 7.3 Remote Alarm Request Flow

Implement the following process:

1. Sender selects a Circle member.
2. Sender configures the alarm time.
3. Sender submits the remote alarm request.
4. Backend authenticates the sender.
5. Backend checks Circle membership.
6. Backend verifies recipient permissions.
7. Backend checks Sleep Shield limits.
8. Backend creates a valid alarm request.
9. FCM sends a notification to the recipient device.
10. Recipient application receives the request.
11. Recipient device validates the request and current permissions.
12. Recipient device schedules the alarm locally.
13. Recipient device reports the scheduling result.
14. Backend updates the request status.
15. Sender receives the scheduling result.

Never display "Alarm scheduled" until the recipient device confirms local scheduling.

## 7.4 Alarm Status

Support statuses such as:

- Pending.
- Delivered.
- Scheduled.
- Ringing.
- Confirmed.
- Dismissed.
- Cancelled.
- Expired.
- Failed.
- Unconfirmed.

Keep request delivery, local scheduling, and wake-up confirmation as separate states.

## 7.5 Sleep Shield

Implement recipient-controlled safety features.

Include:

- Enable or disable remote alarms.
- Approve or block individual users.
- Maximum remote alarms per day.
- Per-contact alarm limits.
- Minimum time between alarms.
- Maximum scheduling horizon.
- Protected sleep periods.
- Recurring alarm permission.
- Pause all remote alarms.
- Revoke permissions.

Apply limits on both the backend and recipient device.

## 7.6 Wake-Up Confirmation

Implement the wake-up confirmation screen.

Possible confirmation methods:

- Simple confirmation.
- Maths challenge.

The maths challenge must not be required to stop or dismiss the ringing alarm.

Do not interpret dismissal alone as proof that the user woke up successfully.

## 7.7 Follow-Up Alarms

Allow recipients to configure optional follow-up alarms.

Implement:

- Enable or disable follow-up.
- Configurable delay.
- Recipient-controlled retry limits.
- Follow-up status.
- Local scheduling on the recipient device.

Never allow a sender to repeatedly trigger follow-up alarms without recipient authorization.

## 7.8 Reliability Handling

Handle:

- Device reboot.
- Time-zone changes.
- Clock changes.
- App force-stop.
- Network disconnection.
- Exact alarm permission revocation.
- Notification permission revocation.
- Battery restrictions.
- App uninstallation.
- Device powered off.

Restore eligible alarms after reboot using the locally stored alarm records.

Be transparent when Android restrictions prevent reliable scheduling or delivery.

Do not depend on an FCM message arriving at the exact alarm time.

## Deliverables

- Local alarm engine.
- Remote alarm request system.
- FCM integration.
- Sleep Shield.
- Wake-up confirmation.
- Maths challenge.
- Follow-up alarm configuration.
- Alarm cancellation.
- Alarm status tracking.
- Reboot recovery.
- Permission handling.

## Completion Criteria

Two different Android devices must be able to exchange remote alarm requests over the internet.

The receiving device must independently validate and schedule alarms.

Unauthorized users must not be able to trigger remote alarms.

All safety limits must be enforced.

---

# 8. Phase 7: Personalized Wake-Up Celebrations

## Objective

Implement personalized celebrations that appear after a successful wake-up confirmation.

This feature should make waking up more enjoyable and give users control over how they celebrate.

## 8.1 Built-In Media Collection

Create a collection of:

- Motivational images.
- Funny memes.
- GIFs.
- Good morning images.
- Short videos.
- Audio-based celebrations.

Use properly licensed or original media.

Organize content into categories.

## 8.2 Gallery Selection

Allow users to select their own media without broad storage permissions:

- **Android Photo Picker** for images, GIFs (where supported), and videos.
- **`ACTION_OPEN_DOCUMENT` (`audio/*`)** for standalone audio files (not supported by Photo Picker).

Support:

- Images.
- GIFs where supported by the selected media source.
- Videos.
- Audio files where supported.

Avoid requesting broad storage permissions when Photo Picker / `ACTION_OPEN_DOCUMENT` is sufficient.

## 8.3 Celebration Preferences

Allow users to:

- Select default celebration.
- Preview media.
- Enable or disable celebrations.
- Change celebrations through Settings.
- Choose whether audio plays.
- Control audio volume.
- Select different celebrations for different Circles.

## 8.4 Circle-Specific Celebrations

Support:

- Global default celebration.
- Per-Circle celebration override.

Example:

- Friends Circle: Funny meme.
- Study Circle: Motivational GIF.
- Family Circle: Good morning image.

## 8.5 Celebration Trigger

Trigger celebrations only after successful wake-up confirmation.

Do not trigger a celebration merely because the alarm was dismissed.

## 8.6 Media Playback

Use Android Media3 where appropriate for video and audio playback.

A push notification should not be expected to autoplay custom GIFs, videos, or audio.

Instead:

1. Backend processes the successful confirmation.
2. Relevant Circle members receive a notification.
3. Notification may display a static preview.
4. Tapping opens the celebration inside Uplift.
5. Media plays according to the recipient's settings and interaction.

## 8.7 Media Storage

Use local storage for private media where practical.

Use Supabase Storage when media needs to be shared with other Circle members.

Implement:

- File size validation.
- File type validation.
- Access restrictions.
- Upload progress.
- Upload failure handling.
- Media deletion.

## Deliverables

- Celebration settings screen.
- Built-in media collection.
- Gallery selection.
- Media preview.
- Audio preferences.
- Circle-specific overrides.
- Celebration display screen.
- Media upload and playback support.

## Completion Criteria

Users must be able to select, preview, save, change, and disable their celebrations.

Celebrations must appear after successful wake-up confirmation and respect Circle privacy settings.

---

# 9. Phase 8: Personal and Collaborative Task Management

## Objective

Implement productivity features that help users manage their own tasks and work together with friends.

## 9.1 Personal Tasks

Allow users to:

- Create tasks.
- Edit tasks.
- Delete tasks.
- Complete tasks.
- Set deadlines.
- Set priorities.
- Add descriptions.
- Add reminders.
- View completed tasks.

Personal tasks must remain private.

## 9.2 Collaborative Tasks

Allow Circle members to:

- Create shared task lists.
- Invite eligible members.
- Add shared tasks.
- Assign tasks.
- Set deadlines.
- Set priorities.
- Add comments.
- Mark tasks complete.
- View group progress.

Only members with access to a particular shared list should be able to view its tasks.

## 9.3 Task Views

Implement:

- Today's tasks.
- Upcoming tasks.
- Completed tasks.
- Overdue tasks.
- Shared tasks.
- Assigned to me.

## 9.4 Task Notifications

Implement reminders for:

- Upcoming deadlines.
- Overdue tasks.
- Task assignments.
- Task completion.
- Shared task updates.

Notifications must be configurable.

## Deliverables

- Personal task management.
- Collaborative task lists.
- Task assignment.
- Task comments.
- Task deadlines.
- Task reminders.
- Task filtering.
- Task completion tracking.

## Completion Criteria

Users must be able to manage private tasks independently and collaborate on shared tasks without exposing personal task information.

---

# 10. Phase 9: Nudges and Reminders

## Objective

Allow users to motivate and remind one another without creating notification spam.

## 10.1 Manual Nudges

Allow Circle members to send nudges such as:

- Drink some water.
- Take a short break.
- Start studying.
- Go for a walk.
- Stop procrastinating.
- Prepare for tomorrow.

## 10.2 Nudge Responses

Allow recipients to respond:

- Done.
- Later.
- Dismiss.

## 10.3 Scheduled Reminders

Allow users to configure recurring reminders.

Examples:

- Daily water reminder.
- Study reminder.
- Exercise reminder.
- Sleep reminder.

## 10.4 Anti-Spam Controls

Implement:

- Mute individual users.
- Limit nudge frequency.
- Notification preferences.
- Block inappropriate senders.
- Rate limiting.
- Permission checks.

## Deliverables

- Manual nudge functionality.
- Nudge notifications.
- Nudge response system.
- Scheduled reminders.
- Mute and notification controls.

## Completion Criteria

Users must be able to send and receive nudges while maintaining control over notification frequency.

---

# 11. Phase 10: Gamification and Leaderboards

## Objective

Make productivity more enjoyable by rewarding consistency and encouraging friendly competition.

## 11.1 XP System

Create a backend-controlled XP system.

Possible activities:

- Successful wake-up confirmation.
- Completing personal tasks.
- Completing shared tasks.
- Completing daily challenges.
- Maintaining streaks.
- Participating in Circle challenges.

XP values should be configurable on the backend.

The client must never be trusted to directly award itself points.

## 11.2 Point Transactions

Every XP award should generate a transaction record.

Track:

- User.
- Activity.
- Points awarded.
- Related task or activity.
- Timestamp.
- Relevant Circle.
- Transaction status.

Prevent duplicate rewards.

## 11.3 Levels

Implement:

- Current XP.
- Current level.
- Progress toward next level.
- Level-up notification.

## 11.4 Streaks

Track:

- Daily productivity streak.
- Wake-up consistency streak.
- Task completion streak.

Define streak rules clearly to avoid inconsistent calculations.

## 11.5 Achievements

Create achievements such as:

- Early Bird.
- Consistency Champion.
- Task Master.
- First Circle.
- Seven-Day Streak.
- Team Player.

## 11.6 Daily and Weekly Leaderboards

Implement Circle-based leaderboards.

Display:

- Member rank.
- Username.
- Profile picture.
- XP earned.
- Rank movement where applicable.

Support:

- Daily leaderboard.
- Weekly leaderboard.

Use server-side calculations and prevent duplicate or fraudulent rewards.

> **Approved Decision (v1.0 Alignment):** Circle leaderboards count **Circle-attributed XP only** (shared tasks, Circle challenges, and alarms explicitly associated with that Circle). Personal tasks and personal wake-ups contribute to personal XP, not automatically to every Circle leaderboard. Private task titles and details are never exposed in leaderboard data.

## 11.7 Challenges

Create simple productivity challenges.

Examples:

- Complete three tasks today.
- Wake up on time five days this week.
- Complete a group study challenge.

## Deliverables

- XP calculation.
- XP transaction system.
- Levels.
- Streak tracking.
- Achievements.
- Daily leaderboard.
- Weekly leaderboard.
- Basic Circle challenges.

## Completion Criteria

Productivity activities must award valid points, leaderboards must update correctly, and users must not be able to manipulate their scores through client-side requests.

---

# 12. Phase 11: Notifications and Integrations

## Objective

Integrate all notification-related features into a consistent notification system.

## 12.1 Firebase Cloud Messaging

Configure Firebase Cloud Messaging.

Implement:

- Device token registration.
- Token refresh.
- Push notification delivery.
- Notification categories.
- Deep links.
- Notification handling.

## 12.2 Notification Categories

Support:

- Remote alarm requests.
- Alarm scheduling confirmations.
- Wake-up confirmations.
- Celebrations.
- Task reminders.
- Task assignments.
- Nudges.
- Circle invitations.
- Achievement unlocks.
- Leaderboard updates.

## 12.3 Notification Preferences

Allow users to control notification categories.

Implement:

- Enable or disable categories.
- Sound preferences.
- Vibration preferences.
- Quiet hours.
- Per-Circle notification settings where appropriate.

Critical alarm behavior must remain distinct from ordinary notifications.

## 12.4 Deep Linking

Implement deep links for:

- Circle invitations.
- Shared tasks.
- Alarm requests.
- Celebrations.
- Achievement pages.

Validate all deep-link destinations and authorization on the backend.

## Deliverables

- FCM integration.
- Notification manager.
- Notification preferences.
- Deep links.
- Notification handling.
- Device token management.

## Completion Criteria

All notification categories must work correctly and open the appropriate application screen.

---

# 13. Phase 12: Home Dashboard and Feature Integration

## Objective

Connect the individual modules into a unified Uplift experience.

## 13.1 Home Dashboard

The home screen should provide a clear overview of the user's productivity.

Display relevant information such as:

- Greeting.
- Upcoming alarm.
- Today's tasks.
- Current streak.
- XP and level.
- Circle activity.
- Pending nudges.
- Recent achievements.

Avoid overwhelming the user with excessive information.

## 13.2 Feature Integration

Connect:

- Authentication with profile.
- Profiles with Circles.
- Circles with remote alarms.
- Alarms with wake-up confirmation.
- Wake-up confirmation with celebrations.
- Tasks with XP.
- Challenges with leaderboards.
- Nudges with notifications.

## 13.3 Application State

Implement consistent loading, success, empty, and error states.

Handle:

- No internet.
- Expired session.
- Failed requests.
- Empty task lists.
- Empty Circles.
- No upcoming alarms.
- Unavailable media.
- Permission denial.

## Deliverables

- Fully integrated home dashboard.
- Connected feature navigation.
- Unified state management.
- Consistent loading and error handling.

## Completion Criteria

Users must be able to navigate between all implemented features without broken flows or inconsistent data.

---

# 14. Phase 13: Testing and Quality Assurance

## Objective

Ensure the application is reliable, secure, usable, and ready for private beta testing.

Testing must happen throughout development, not only at the end.

## 14.1 Unit Testing

Test:

- Authentication logic.
- Validation functions.
- XP calculations.
- Streak calculations.
- Alarm scheduling logic.
- Permission checks.
- Task operations.
- Repository logic.

## 14.2 Integration Testing

Test:

- Android and Supabase communication.
- Authentication sessions.
- Circle membership.
- Invitation flows.
- Remote alarm requests.
- FCM notifications.
- Task synchronization.
- XP transactions.
- Media uploads.

## 14.3 UI Testing

Test:

- Registration.
- Login.
- Navigation.
- Profile editing.
- Circle creation.
- Alarm creation.
- Task creation.
- Celebration selection.
- Settings.

## 14.4 Alarm Testing

This is one of the highest-priority testing areas.

Test:

- Alarm scheduling.
- Alarm ringing.
- Alarm dismissal.
- Wake-up confirmation.
- Follow-up alarms.
- Reboot recovery.
- Time-zone changes.
- Offline behavior.
- Permission revocation.
- Battery restrictions.
- Duplicate requests.
- Alarm cancellation.

Use multiple physical devices from different Android manufacturers.

## 14.5 Security Testing

Test:

- Unauthorized database access.
- RLS policy enforcement.
- Circle data isolation.
- Private task privacy.
- Alarm permission bypass attempts.
- Unauthorized XP modification.
- Replay attacks.
- Duplicate requests.
- Invitation abuse.
- API rate limiting.
- Invalid media uploads.

## 14.6 Performance Testing

Measure:

- App launch time.
- Screen navigation time.
- API response time.
- Database query performance.
- Image and video loading.
- Memory consumption.
- Battery consumption.

## 14.7 Beta Testing

Distribute the application to a small group of trusted users.

Collect feedback on:

- Usability.
- Alarm reliability.
- Battery behavior.
- Notification experience.
- UI clarity.
- Bugs.
- Feature usefulness.

Use the feedback to prioritize fixes.

## Deliverables

- Unit tests.
- Integration tests.
- UI tests.
- Alarm reliability test report.
- Security test report.
- Performance test report.
- Bug tracking list.
- Beta feedback report.

## Completion Criteria

No critical security issues or major alarm reliability bugs should remain unresolved before public release.

---

# 15. Phase 14: Deployment and Private Beta

## Objective

Prepare Uplift for controlled distribution and real-world usage.

## 15.1 Backend Deployment

Prepare Supabase for beta usage.

Configure:

- Production database migrations.
- RLS policies.
- Edge Functions.
- Storage access rules.
- Authentication settings.
- Environment configuration.
- Database backups where available.

Do not expose service-role credentials in the Android application.

## 15.2 Android Release Build

Configure:

- Release build variant.
- Application version.
- App icon.
- App name.
- Signing configuration.
- ProGuard/R8 rules where appropriate.
- Release logging configuration.

## 15.3 APK Generation

Generate a signed release APK through Android Studio.

Keep the signing keystore and passwords securely backed up.

Never commit signing credentials to GitHub.

## 15.4 Private Beta Distribution

Initially distribute the signed APK to a small group of trusted testers.

Test:

- Installation.
- Login.
- Updates.
- Remote alarms.
- Notifications.
- Data synchronization.
- Battery behavior.

A signed APK can be distributed privately without publishing the app on Google Play.

## 15.5 Beta Monitoring

Monitor:

- Crash reports.
- Failed API requests.
- Alarm scheduling failures.
- Notification delivery issues.
- Database errors.
- User feedback.

Avoid collecting unnecessary personal information in logs.

## Deliverables

- Production-like Supabase configuration.
- Signed release APK.
- Private beta distribution.
- Beta testing documentation.
- Bug and feedback reports.

## Completion Criteria

The app must install and function correctly on supported physical Android devices and successfully complete the primary user journeys.

---

# 16. Phase 15: Final Polish and Public Release Preparation

## Objective

Prepare Uplift for a stable public launch.

## 16.1 UI Polish

Improve:

- Animations.
- Transitions.
- Loading indicators.
- Empty states.
- Error messages.
- Accessibility.
- Typography.
- Layout consistency.
- Responsive behavior.

## 16.2 Performance Optimization

Optimize:

- Database queries.
- Network calls.
- Image loading.
- Media playback.
- Background work.
- Battery consumption.
- Application startup.

## 16.3 Accessibility

Implement:

- Accessible labels.
- Appropriate touch target sizes.
- Sufficient color contrast.
- Screen reader support.
- Text scaling.
- Clear error messages.

## 16.4 Privacy and Legal Preparation

Prepare:

- Privacy policy.
- Terms of service.
- Account deletion process.
- Data retention policy.
- User reporting and blocking procedures.
- Permission explanations.

Review applicable Google Play requirements.

## 16.5 Play Store Preparation

Prepare:

- App name.
- App description.
- App icon.
- Screenshots.
- Feature graphics.
- Privacy policy URL.
- Content rating.
- Store listing.

Review current Google Play developer and testing requirements before publishing.

## 16.6 Final Release

Perform a final release checklist.

Verify:

- No critical crashes.
- No unresolved security issues.
- Alarm functionality tested.
- Permissions handled correctly.
- Authentication functional.
- Database policies verified.
- Notifications functional.
- Account deletion available.
- Privacy documentation available.

## Deliverables

- Final polished Android application.
- Production backend.
- Privacy policy.
- Terms of service.
- Store listing assets.
- Release APK or Android App Bundle.
- Final release checklist.

## Completion Criteria

Uplift is stable, secure, documented, and ready for public distribution.

---

# 17. Features to Exclude from Version 1

To avoid unnecessary complexity, the following features should not be implemented during the first release.

## 17.1 Full Group Chat

A complete real-time messaging system introduces additional complexity involving:

- Message delivery.
- Message storage.
- Deletion.
- Blocking.
- Reporting.
- Moderation.
- Notifications.

Defer full chat to a later version.

## 17.2 AI Productivity Assistant

An AI assistant could provide:

- Personalized productivity advice.
- Task recommendations.
- Daily planning.
- Habit analysis.

However, it introduces additional API costs and development complexity.

Defer it until the core productivity features are stable.

## 17.3 Global Leaderboards

Start with Circle-based leaderboards.

Global leaderboards can be considered after the application has a meaningful user base and reliable anti-cheat mechanisms.

## 17.4 Shared Calendar

A full shared calendar with advanced scheduling and integrations can be developed later.

## 17.5 iOS Application

Focus on Android first.

Develop an iOS version after validating the product and its alarm architecture.

## 17.6 Advanced Analytics

Avoid complex productivity analytics and detailed behavioral reports in Version 1.

Start with basic statistics, XP, streaks, and achievements.

## 17.7 Complex Customization

Avoid excessive themes, animations, profile customization, and advanced personalization features until the core application is stable.

---

# 18. Recommended Development Order

The following sequence should be followed to reduce dependencies and development risk.

| Order | Module | Priority |
|---|---|---|
| 1 | Project Setup | Critical |
| 2 | Design System | High |
| 3 | Backend and Database | Critical |
| 4 | Authentication | Critical |
| 5 | User Profiles | High |
| 6 | Circles and Invitations | Critical |
| 7 | Local Alarm Engine | Critical |
| 8 | Remote Alarm System | Critical |
| 9 | Sleep Shield | Critical |
| 10 | Wake-Up Confirmation | Critical |
| 11 | Personalized Celebrations | High |
| 12 | Personal Tasks | High |
| 13 | Collaborative Tasks | High |
| 14 | Nudges and Reminders | Medium |
| 15 | XP and Gamification | High |
| 16 | Circle Leaderboards | High |
| 17 | Notifications Integration | Critical |
| 18 | Home Dashboard Integration | High |
| 19 | Testing and Security | Critical |
| 20 | Private Beta | Critical |
| 21 | Final Polish and Release | High |

Note: Notification infrastructure should be developed early enough to support the alarm system. The sequence above represents the feature integration order, not a requirement to postpone FCM setup until the end.

---

# 19. Project Milestones

## Milestone 1: Foundation Ready

**Expected outcome:**

- Android project created.
- GitHub configured.
- Design system established.
- Navigation working.
- Supabase connected.

## Milestone 2: Account and Social System Ready

**Expected outcome:**

- Registration and login.
- User profiles.
- Circle creation.
- Invitations.
- Membership permissions.

## Milestone 3: Shared Alarm System Ready

**Expected outcome:**

- Local alarms.
- Remote alarm requests.
- FCM integration.
- Sleep Shield.
- Wake-up confirmation.
- Follow-up alarms.
- Alarm reliability testing.

## Milestone 4: Productivity Features Ready

**Expected outcome:**

- Personal tasks.
- Collaborative tasks.
- Nudges.
- Reminders.
- Personalized celebrations.

## Milestone 5: Gamification Ready

**Expected outcome:**

- XP.
- Levels.
- Streaks.
- Achievements.
- Daily and weekly Circle leaderboards.

## Milestone 6: Beta Ready

**Expected outcome:**

- Integrated application.
- Security testing.
- Real-device testing.
- Signed APK.
- Private beta distribution.

## Milestone 7: Public Release Ready

**Expected outcome:**

- Final UI polish.
- Performance optimization.
- Privacy documentation.
- Production configuration.
- Store listing.
- Release build.

---

# 20. Development Standards

Follow these standards throughout implementation.

## 20.1 Code Quality

- Use Kotlin best practices.
- Follow a consistent naming convention.
- Avoid excessively large classes.
- Keep UI and business logic separated.
- Use repositories for data access.
- Use ViewModels for screen-level state.
- Use Kotlin Coroutines and Flow for asynchronous operations.
- Avoid duplicated code.
- Document complex business logic.

## 20.2 Architecture

Use a modular architecture based on:

- Presentation layer.
- Domain layer where useful.
- Data layer.
- Repository pattern.
- Dependency injection.

Use a dependency injection framework such as Hilt when the project structure justifies it.

Do not introduce unnecessary architectural complexity.

## 20.3 Backend Security

- Enable RLS on user-facing tables.
- Validate sensitive operations server-side.
- Never trust client-submitted permissions.
- Never allow direct client-side XP manipulation.
- Protect privileged credentials.
- Use request IDs and idempotency for alarm operations.
- Apply rate limits.
- Validate uploaded media.
- Enforce Circle membership checks.

## 20.4 Git Workflow

Use small, meaningful commits.

Examples:

- `feat: add authentication screens`
- `feat: implement circle creation`
- `feat: add local alarm scheduling`
- `fix: handle alarm permission denial`
- `test: add alarm scheduling tests`
- `docs: update backend schema`

Avoid committing broken or untested code to the main branch.

## 20.5 AI-Assisted Development

AI coding tools may be used to:

- Generate boilerplate.
- Explain Kotlin code.
- Create Compose components.
- Write tests.
- Review architecture.
- Debug errors.
- Generate database migrations.
- Improve documentation.

However:

1. Never blindly accept generated code.
2. Review all authentication and authorization logic.
3. Test generated alarm code on physical devices.
4. Verify database migrations before applying them.
5. Never expose API secrets to AI tools unnecessarily.
6. Understand the code before integrating it.
7. Commit working changes regularly.

---

# 21. Final Version 1 Deliverable

At the end of the implementation process, Uplift Version 1 should contain:

### Account and Profile

- Registration.
- Login.
- Password recovery.
- User profile.
- Profile editing.

### Social Features

- Create Circles.
- Join Circles.
- Invite friends.
- Circle membership management.
- Role-based permissions.

### Shared Alarm System

- Local alarms.
- Remote alarms.
- Sleep Shield.
- Wake-up confirmation.
- Maths challenge.
- Optional follow-up alarms.
- Alarm status tracking.
- Cancellation and revocation.

### Personalized Celebrations

- Built-in media collection.
- Gallery media selection.
- Image, GIF, video, and audio support where supported.
- Global celebration preference.
- Circle-specific overrides.
- Preview and disable controls.

### Productivity

- Personal tasks.
- Collaborative task lists.
- Task assignments.
- Deadlines.
- Task reminders.
- Manual nudges.
- Scheduled reminders.

### Gamification

- XP.
- Levels.
- Streaks.
- Achievements.
- Daily Circle leaderboard.
- Weekly Circle leaderboard.
- Basic productivity challenges.

### Infrastructure

- Supabase backend.
- PostgreSQL database.
- Authentication.
- Storage.
- Realtime where needed.
- Edge Functions.
- Firebase Cloud Messaging.
- Android local alarm scheduling.
- Room persistence.
- Secure permissions.
- Error handling.

---

# 22. Final Implementation Strategy

Uplift should not be built as one massive application in a single development cycle.

The recommended approach is:

1. Establish the Android project and design system.
2. Build the backend and database foundation.
3. Implement authentication and user profiles.
4. Build Circles and membership management.
5. Develop and thoroughly test the local alarm engine.
6. Implement the remote alarm architecture.
7. Add Sleep Shield and wake-up confirmation.
8. Add personalized wake-up celebrations.
9. Implement personal and collaborative tasks.
10. Add nudges and reminders.
11. Implement gamification and leaderboards.
12. Integrate all modules into the home dashboard.
13. Conduct comprehensive testing.
14. Release a private beta.
15. Fix issues and prepare the public release.

**Most important development rule:**

The shared alarm system is Uplift's most technically sensitive feature. It must be reliable, permission-controlled, and secure before expanding the application with additional social and productivity features.

The goal is not simply to build an application with many features. The goal is to build a dependable product that users can trust with their daily routines.

---

**End of Document**

# Uplift --- Product Requirements Document (PRD)

**Version:** 1.0\
**Product:** Uplift\
**Tagline:** Grow together. Get things done.\
**Platform:** Android first, iOS in a later phase\
**Product Category:** Social Productivity / Accountability\
**Document Status:** Initial product specification

------------------------------------------------------------------------

## 1. Product Overview

### 1.1 What is Uplift?

Uplift is a social productivity application that helps people build
better routines, wake up on time, complete tasks, and stay consistent
through the support of friends and trusted groups.

Unlike traditional productivity applications that focus primarily on
individual task management, Uplift introduces a social accountability
layer.

Users can create private groups called **Circles**, invite friends or
family, schedule shared alarms, send motivational nudges, collaborate on
tasks, and earn points for completing productive activities.

The objective is to make productivity less isolating and more enjoyable
by combining personal progress with positive social interaction.

### 1.2 Product Vision

To make personal growth and productivity more enjoyable by helping
people stay accountable, motivated, and consistent together.

### 1.3 Core Product Pillars

1.  **Wake Together:** Help friends wake up on time through shared and
    remote alarms.
2.  **Stay Consistent:** Encourage daily habits, routines, and
    accountability.
3.  **Get Things Done:** Provide personal and collaborative task
    management.
4.  **Make Productivity Fun:** Introduce XP, achievements, streaks,
    challenges, and leaderboards.
5.  **Stay Connected:** Enable positive interactions through Circles,
    nudges, and shared progress.

### 1.4 Product Differentiation

Uplift is not intended to be another conventional alarm clock or to-do
list.

Its differentiation comes from connecting these activities:

-   A friend can help another friend wake up.
-   Users can see shared productivity progress.
-   Friends can encourage each other through nudges.
-   Group members can work towards common goals.
-   Productive activities contribute to gamification and friendly
    competition.

**Core proposition:** Productivity becomes easier to maintain when
people support each other.

------------------------------------------------------------------------

## 2. Problem Statement

Many people struggle with maintaining productive routines, even when
they have clear goals.

Existing productivity tools generally help users organise their
activities but do not adequately address the motivational and
accountability problems that prevent users from following through.

### Problems Uplift aims to solve

**1. Difficulty waking up consistently**

People frequently dismiss alarms, snooze repeatedly, or struggle to wake
up without external accountability.

**2. Lack of accountability**

Traditional alarm and task applications operate individually. Users
often have nobody checking whether they actually followed through.

**3. Declining motivation**

Maintaining habits and completing repetitive daily tasks can become
boring over time.

**4. Fragmented productivity tools**

Users may need separate applications for alarms, reminders, task
management, habit tracking, and social communication.

**5. Lack of enjoyable productivity experiences**

Many productivity applications focus on tracking progress but do not
make the process particularly engaging or social.

### Problem Uplift provides

A unified platform where users can organise their productivity, receive
support from trusted people, and enjoy making progress together.

------------------------------------------------------------------------

## 3. Target Users

### 3.1 Primary Target Audience

**Students and college communities**

-   Students who struggle with waking up for classes.
-   Friends who study together.
-   Students preparing for examinations.
-   People who want to maintain study schedules and daily routines.
-   College groups looking for friendly productivity challenges.

### 3.2 Secondary Target Audience

**Young professionals**

-   Individuals trying to maintain work routines.
-   People working remotely.
-   Professionals who need accountability for personal goals.

**Friends and families**

-   Friends who want to motivate each other.
-   Family members who want to help one another maintain routines.
-   Small groups with shared goals.

### 3.3 Initial User Personas

**Persona A: The Inconsistent Student**

Has a busy academic schedule but frequently struggles with waking up and
maintaining consistency.

Primary needs: - Reliable alarms. - Accountability from friends. - Study
reminders. - Daily productivity tracking.

**Persona B: The Competitive Friend**

Enjoys challenges, achievements, and friendly competition.

Primary needs: - XP and points. - Circle leaderboards. - Streaks and
achievements. - Shared challenges.

**Persona C: The Supportive Friend**

Wants to help friends stay consistent and achieve their goals.

Primary needs: - Remote alarms. - Motivational nudges. - Shared tasks. -
Visibility into friends' shared progress.

------------------------------------------------------------------------

## 4. Product Structure

### 4.1 Circles

Circles are private groups that form the social foundation of Uplift.

Examples: - College Friends - Study Group - Family - Gym Buddies

Users can create or join multiple Circles.

Circle functionality: - Create a Circle. - Invite members. - Join using
an invitation. - View Circle members. - Manage membership and
permissions. - Access shared activities. - View Circle productivity
leaderboard.

**Privacy principle:** Joining a Circle must not automatically expose a
user's private tasks, personal information, or activities. Users control
what they share.

### 4.2 Main Application Navigation

The proposed primary navigation consists of:

1.  **Home:** Daily overview, upcoming alarms, tasks, and productivity
    progress.
2.  **Circles:** Groups, members, shared activities, and leaderboards.
3.  **Tasks:** Personal and collaborative task management.
4.  **Activity:** Productivity history, achievements, streaks, and
    progress.
5.  **Profile/Settings:** Personalisation, account, permissions, and
    preferences.

The exact navigation layout can be refined during UI/UX design.

------------------------------------------------------------------------

## 5. Core Features and Functional Requirements

### 5.1 User Authentication and Profiles

Users must be able to create accounts and securely access their
profiles.

Requirements: - Email and password registration. - Login and logout. -
Password recovery. - Basic profile information. - Profile picture. -
Username and display name. - Account settings. - Ability to manage
privacy preferences.

### 5.2 Circles and Social Accountability

Users must be able to create private groups and invite trusted people.

Requirements: - Create, join, and leave Circles. - Invite members using
invitation links or codes. - View Circle membership. - Assign
appropriate admin/member permissions. - Remove members where
authorised. - Manage visibility of personal productivity information. -
Allow members to mute or block unwanted interactions.

### 5.3 Shared and Remote Alarms

This is one of Uplift's primary differentiating features.

A user should be able to schedule an alarm on a trusted friend's device,
provided the recipient has authorised that person beforehand.

**Functional requirements:**

-   Users can create alarms for themselves.
-   Users can send remote alarm requests to authorised Circle members.
-   Recipients must grant remote alarm permissions before receiving
    remote alarms.
-   Recipients can define which people are authorised to schedule alarms
    for them.
-   The receiving device schedules the alarm locally.
-   The sender can see whether the request was accepted and successfully
    scheduled.
-   Alarm status must distinguish between pending, scheduled, cancelled,
    completed, and unconfirmed.
-   Users can cancel eligible alarms.
-   Recipients can disable remote alarms at any time.

**Important technical principle:**

Remote alarm requests are processed by the backend and delivered to the
receiving device. The receiving device is responsible for scheduling and
ringing the alarm locally.

The backend must never claim an alarm is scheduled until the receiving
device confirms successful local scheduling.

### 5.4 Sleep Shield and Alarm Protection

Sleep Shield protects users from unwanted or excessive remote alarms.

Requirements:

-   Global remote alarm limits.
-   Per-contact alarm limits.
-   Minimum interval between remote alarms.
-   Daily alarm count limits.
-   Scheduling horizon limits.
-   Protected sleep periods and quiet windows.
-   Permission revocation.
-   Ability to block individual users.
-   Ability to pause all remote alarms.
-   Cancellation of pending requests after permission revocation.
-   Protection against repeated or malicious requests.

Recurring remote alarms must require separate recipient authorisation.

### 5.5 Wake-Up Confirmation

Uplift should encourage users to genuinely wake up rather than simply
dismiss an alarm.

Requirements:

-   Provide an optional maths-based wake-up confirmation challenge.
-   Allow users to configure their confirmation preferences.
-   Record successful confirmation separately from alarm dismissal.
-   Notify authorised Circle members of the resulting wake-up status.
-   Clearly distinguish between confirmed and unconfirmed wake-ups.

The maths challenge must never be the only way to stop a ringing alarm.
Users must retain the ability to dismiss or stop the alarm safely.

### 5.6 Follow-Up Alarm and Escalation

Users may configure a follow-up alarm if they fail to confirm waking up.

Requirements:

-   Follow-up alarms must be enabled by the recipient beforehand.
-   Recipients can configure the delay and escalation behaviour.
-   Follow-up alarms are scheduled locally.
-   Recipients can cancel or disable them.
-   All follow-up alarms remain subject to Sleep Shield limits.
-   Senders cannot repeatedly trigger unlimited follow-up alarms.

### 5.7 Personalised Wake-Up Celebrations

After successful wake-up confirmation, Uplift should provide a
personalised celebration experience.

Users can choose content that matches their preferences.

**Supported media:** - Images. - GIFs. - Videos. - Audio. - Media
without sound.

**Media sources:** - Uplift's built-in media collection. - User-selected
content from their phone gallery.

**Functional requirements:**

-   Users configure their default celebration beforehand.
-   Users can change it anytime through Settings.
-   Users can preview content before saving.
-   Users can disable celebrations.
-   Users can optionally enable audio.
-   Users can configure a different celebration for individual Circles.
-   Celebrations trigger only after successful wake-up confirmation.
-   Celebration sharing follows the user's selected Circle privacy
    settings.

Examples: - Study Circle: motivational GIF. - Friends Circle: funny
meme. - Family Circle: good morning image.

A global default celebration should apply unless a Circle-specific
override exists.

**Technical consideration:** Push notifications should not be relied
upon to autoplay custom GIFs, videos, or audio. Notifications can
provide a static preview; opening Uplift displays the complete
celebration with user-controlled playback.

### 5.8 Nudges and Reminders

Users should be able to encourage friends through lightweight reminders.

Examples: - Drink some water. - Start studying. - Take a short break. -
Go for a walk. - Stop procrastinating. - Prepare for tomorrow.

Requirements:

-   Send manual nudges to Circle members.
-   Provide quick-response options such as Done and Later.
-   Allow recurring scheduled reminders.
-   Allow recipients to mute or limit nudges.
-   Apply anti-spam limits.
-   Support group challenges and voluntary check-ins.

Nudges should be lightweight notifications, not full-screen alarms.

### 5.9 Personal and Collaborative To-Do Lists

Uplift should support both individual productivity and group task
completion.

**Personal tasks:** - Create, edit, and delete tasks. - Set deadlines. -
Set priorities. - Mark tasks complete. - Add reminders. - Track daily
progress.

Personal tasks remain private by default.

**Shared tasks:** - Create collaborative task lists. - Invite specific
members to a shared list. - Assign tasks to members. - Set deadlines and
priorities. - Add comments. - Track completion progress. - Send task
reminders.

Joining a Circle must not automatically grant access to every shared
task list. Access is controlled by the list's membership permissions.

### 5.10 Gamification and Leaderboards

Gamification is intended to make productivity more enjoyable and
encourage consistency.

**Core components:**

-   XP points.
-   Levels.
-   Daily and weekly streaks.
-   Achievements.
-   Badges.
-   Daily challenges.
-   Circle leaderboards.

Users earn points for meaningful productive activities.

Potential XP examples:

  Activity                             Proposed XP
  ---------------------------------- -------------
  Successful on-time wake-up                   +20
  Complete a personal task                     +10
  Complete an assigned shared task             +15
  Complete a daily water goal                  +10
  Complete a study session                     +20
  Complete all daily goals               +25 bonus

These values are initial balancing suggestions, not final rules.

**Leaderboard requirements:**

-   Daily Circle leaderboard.
-   Weekly Circle leaderboard.
-   Display member rankings.
-   Display earned XP.
-   Display streaks and achievements.
-   Reset leaderboard periods without deleting lifetime progress.

> **Approved Decision (v1.0 Alignment):** Circle leaderboards count **Circle-attributed XP only** (shared tasks, Circle challenges, and alarms explicitly associated with that Circle). Personal tasks and personal wake-ups contribute to personal XP, not automatically to every Circle leaderboard. Private task titles and details are never exposed in leaderboard data.

**Anti-abuse requirements:**

-   Prevent duplicate rewards for the same task.
-   Limit repetitive point-generating activities.
-   Do not award wake-up points for simply dismissing an alarm.
-   Use meaningful completion validation.
-   Avoid rewarding spam or artificial activity.

Global leaderboards are outside the initial release.

------------------------------------------------------------------------

## 6. User Stories

### 6.1 Account and Circle Management

-   As a new user, I want to create an account so that I can use Uplift.
-   As a user, I want to create a Circle so that I can invite friends.
-   As a user, I want to join a Circle through an invitation so that I
    can participate in shared activities.
-   As a Circle admin, I want to manage membership so that the group
    remains controlled.
-   As a user, I want to control what information I share so that my
    privacy is protected.

### 6.2 Alarms

-   As a user, I want to schedule my own alarm so that I can wake up on
    time.
-   As a user, I want to schedule an alarm for an authorised friend so
    that I can help them wake up.
-   As a recipient, I want to approve trusted contacts beforehand so
    that only authorised people can schedule alarms for me.
-   As a recipient, I want to configure Sleep Shield so that I am
    protected from excessive alarms.
-   As a user, I want to complete a wake-up challenge so that my wake-up
    can be confirmed.
-   As a recipient, I want to configure a follow-up alarm so that I have
    another opportunity to wake up if I miss the first one.

### 6.3 Celebrations

-   As a user, I want to choose a GIF or meme so that my wake-up
    experience feels personal.
-   As a user, I want to select media from my phone gallery so that I
    can use content I already like.
-   As a user, I want to enable or disable audio so that celebrations
    match my preferences.
-   As a user, I want to set different celebrations for different
    Circles so that each group has a unique experience.
-   As a user, I want to change my celebration in Settings whenever I
    want.

### 6.4 Productivity

-   As a user, I want to create private tasks so that I can manage my
    personal responsibilities.
-   As a user, I want to create shared task lists so that I can
    collaborate with friends.
-   As a user, I want to send nudges so that I can encourage friends.
-   As a user, I want to schedule reminders so that I do not forget
    important activities.

### 6.5 Gamification

-   As a user, I want to earn XP for completing productive activities so
    that I feel rewarded.
-   As a user, I want to maintain streaks so that I stay consistent.
-   As a user, I want to compete on Circle leaderboards so that
    productivity becomes more enjoyable.
-   As a user, I want to participate in challenges so that I can work
    towards shared goals.

------------------------------------------------------------------------

## 7. MVP Scope --- Version 1

The MVP should deliver a functional and reliable social productivity
experience without attempting to build every possible feature.

### 7.1 Must-Have Features

**Account and social foundation** - Registration and login. - Basic user
profiles. - Create and join Circles. - Invitation system. - Basic
membership and permission management.

**Alarm system** - Personal alarms. - Remote alarm requests. -
Pre-authorised trusted contacts. - Local alarm scheduling on recipient
devices. - Alarm status and confirmation. - Maths-based wake-up
confirmation. - Basic Sleep Shield controls. - Basic follow-up alarm
configuration. - Cancellation and permission revocation.

**Celebrations** - Built-in media collection. - Gallery media
selection. - Image, GIF, video, and audio support. - Default celebration
configuration. - Optional Circle-specific celebrations. - Preview, audio
control, and disable option. - Trigger after successful wake-up
confirmation.

**Productivity** - Personal to-do lists. - Basic shared task lists. -
Task assignment. - Manual nudges. - Basic scheduled reminders.

**Gamification** - XP system. - Daily and weekly Circle leaderboards. -
Basic streak tracking. - Achievements and levels. - Initial daily
challenges.

### 7.2 MVP Non-Goals

The following are deliberately excluded from Version 1:

-   Full real-time group chat.
-   Shared calendar and calendar integrations.
-   AI productivity assistant.
-   Global leaderboards.
-   iOS application.
-   Advanced analytics and productivity reports.
-   Complex social feeds.
-   Public user discovery.
-   Extensive customisation of every UI component.

### 7.3 MVP Completion Criteria

The MVP can be considered ready for private beta when:

1.  Users can register, log in, and create profiles.
2.  Users can create Circles and invite other users.
3.  Authorised users can send remote alarm requests.
4.  Receiving devices can schedule and ring alarms locally under
    supported Android conditions.
5.  Sleep Shield correctly blocks unauthorised and excessive requests.
6.  Users can confirm waking up and receive their configured
    celebrations.
7.  Personal and shared tasks work correctly.
8.  Nudges and reminders can be delivered.
9.  XP and Circle leaderboards update correctly.
10. Privacy and permissions are enforced by the backend and app.
11. Core functionality has been tested across multiple physical Android
    devices.

------------------------------------------------------------------------

## 8. Features to Avoid in Version 1

The following features could increase development complexity without
being essential to validating Uplift's core value proposition.

### 8.1 Full Chat System

Real-time messaging introduces additional requirements: - Message
delivery and storage. - Deletion and moderation. - Blocking and
reporting. - Notification management. - Membership and access control.

**Decision:** Defer to a future version. Use existing task comments and
lightweight interactions where necessary.

### 8.2 AI Productivity Assistant

An AI assistant could eventually suggest routines, help organise tasks,
and provide productivity insights.

However, it introduces additional development, infrastructure, and cost
considerations.

**Decision:** Defer until core productivity workflows are validated.

### 8.3 Shared Calendar

A shared calendar adds event management, recurring scheduling, time-zone
handling, and calendar synchronisation complexity.

**Decision:** Defer to a later release.

### 8.4 Global Leaderboards

Global rankings may create unhealthy competition and require stronger
anti-cheat systems.

**Decision:** Start with private Circle leaderboards.

### 8.5 Public Social Network

Public profiles, follower systems, feeds, and open communities would
significantly expand moderation and privacy requirements.

**Decision:** Keep Uplift focused on trusted Circles.

### 8.6 Advanced Analytics

Detailed productivity graphs, reports, predictive insights, and
AI-generated summaries are not necessary to validate the initial
experience.

**Decision:** Start with basic progress, streaks, XP, and achievements.

### 8.7 iOS Development

Supporting Android and iOS simultaneously would increase initial
engineering and testing requirements, particularly for alarm
functionality.

**Decision:** Launch Android first and evaluate iOS after validating the
product.

------------------------------------------------------------------------

## 9. Success Metrics and KPIs

Uplift should measure whether users are becoming more consistent and
whether social accountability improves engagement.

### 9.1 Acquisition Metrics

  -----------------------------------------------------------------------
  Metric                              What it measures
  ----------------------------------- -----------------------------------
  New registrations                   Number of new users

  Circle creation rate                Users creating Circles

  Invitation acceptance rate          Successful social onboarding

  Activation rate                     Users completing initial setup and
                                      first meaningful activity
  -----------------------------------------------------------------------

### 9.2 Engagement Metrics

  Metric                         What it measures
  ------------------------------ --------------------------------------
  DAU                            Daily active users
  WAU                            Weekly active users
  DAU/MAU                        Overall engagement frequency
  Tasks completed                Productivity activity
  Nudges sent and responded to   Social interaction
  Alarms scheduled               Alarm feature usage
  Celebration interactions       Engagement with wake-up celebrations
  Active Circles                 Groups with recurring activity

### 9.3 Retention Metrics

-   Day 1 retention.
-   Day 7 retention.
-   Day 30 retention.
-   Weekly active Circle percentage.
-   Percentage of users maintaining a weekly productivity streak.

### 9.4 Core Product Metrics

**Primary North Star Metric: Weekly Active Productive Users (WAPU).**

A user qualifies as a weekly active productive user when they complete
at least one meaningful productive activity during the week, such as a
confirmed wake-up or a completed task.

Additional metrics:

-   Successful alarm scheduling rate.
-   Successful wake-up confirmation rate.
-   Remote alarm request success rate.
-   Percentage of users completing at least one task daily.
-   Average productive activities per user per week.
-   Circle participation rate.

### 9.5 Initial Target Benchmarks

These are proposed targets for the first private beta, not established
industry benchmarks.

  Metric                                                   Initial target
  ------------------------------------------------------ ----------------
  Registration-to-first-Circle conversion                             60%
  Invitation acceptance rate                                          50%
  Day 7 retention                                                     30%
  Weekly active users completing a productive activity                50%
  Successful remote alarm scheduling                                  95%
  Core app crash-free sessions                                        99%

Alarm reliability should be evaluated only across supported device and
permission conditions. A successful backend request alone does not count
as a successfully scheduled alarm.

------------------------------------------------------------------------

## 10. Non-Functional Requirements

### 10.1 Security and Privacy

-   Secure authentication.
-   Backend-enforced access permissions.
-   Database Row Level Security.
-   Secure invitation handling.
-   Rate limiting.
-   Protection against replayed requests.
-   Private personal tasks by default.
-   User-controlled sharing.
-   Account deletion support.
-   Appropriate data retention and deletion policies.

### 10.2 Reliability

-   Remote alarm requests must have clear delivery and scheduling
    states.
-   Duplicate requests must not create duplicate alarms.
-   Alarm scheduling must be handled locally.
-   The application should restore eligible alarms after device reboot.
-   Handle time-zone and clock changes.
-   Clearly communicate exact-alarm and notification permission
    requirements.
-   Handle offline devices and expired requests.
-   Explain limitations when the device is powered off, force-stopped,
    or affected by manufacturer battery restrictions.

### 10.3 Performance

-   Responsive navigation and UI.
-   Lightweight notifications.
-   Efficient media loading.
-   Local persistence for critical alarm state.
-   Avoid unnecessary background processing.

### 10.4 Accessibility

-   Readable text and adequate contrast.
-   Clear alarm controls.
-   Accessible touch targets.
-   User-controlled audio.
-   No critical action dependent solely on sound or colour.

------------------------------------------------------------------------

## 11. Proposed Technology Stack

  Layer                    Technology
  ------------------------ --------------------------
  Android development      Kotlin
  UI                       Jetpack Compose
  IDE                      Android Studio
  Backend                  Supabase
  Database                 PostgreSQL via Supabase
  Authentication           Supabase Auth
  Backend logic            Supabase Edge Functions
  Push notifications       Firebase Cloud Messaging
  Local alarm scheduling   Android AlarmManager
  Alarm event handling     BroadcastReceiver
  Local persistence        Room
  Media playback           Android Media3
  Media selection          Android Photo Picker
  Version control          Git and GitHub
  UI/UX design             Figma

The initial architecture should remain relatively simple. Avoid
introducing microservices, Kubernetes, Redis, or a separate backend
server unless future scale and requirements justify them.

------------------------------------------------------------------------

## 12. Development Roadmap

### Phase 1 --- Foundation

-   Set up Android Studio and Kotlin.
-   Create the Android project.
-   Establish GitHub repository.
-   Set up Supabase.
-   Build the initial app navigation and UI.

### Phase 2 --- Authentication and Circles

-   Registration and login.
-   Profiles.
-   Circle creation and joining.
-   Invitation system.
-   Permissions and membership management.

### Phase 3 --- Shared Alarm Engine

-   Personal alarms.
-   Remote alarm requests.
-   Local alarm scheduling.
-   Sleep Shield.
-   Wake-up confirmation.
-   Follow-up alarms.
-   Alarm status handling.

### Phase 4 --- Productivity

-   Personal tasks.
-   Shared task lists.
-   Nudges.
-   Scheduled reminders.

### Phase 5 --- Celebrations and Gamification

-   Personalised wake-up celebrations.
-   Built-in media and gallery selection.
-   XP and levels.
-   Streaks and achievements.
-   Daily and weekly Circle leaderboards.
-   Daily challenges.

### Phase 6 --- Testing and Private Beta

-   Test on multiple Android devices.
-   Test remote alarm reliability.
-   Test permissions and abuse prevention.
-   Test backend security.
-   Distribute signed APKs to a small group of users.
-   Collect feedback and fix critical issues.

### Phase 7 --- Public Launch Preparation

-   Refine UI/UX.
-   Prepare privacy policy and terms.
-   Improve reliability and monitoring.
-   Prepare Google Play release.
-   Evaluate iOS development.

------------------------------------------------------------------------

## 13. Risks and Mitigation

  -----------------------------------------------------------------------
  Risk                                Mitigation
  ----------------------------------- -----------------------------------
  Android manufacturer restrictions   Test across real devices and
  affect alarms                       clearly explain supported
                                      conditions

  Unwanted remote alarms              Sleep Shield, pre-authorisation,
                                      rate limits, revocation

  Fake productivity activity          Server-side XP validation and
                                      reward caps

  Users stop using the app            Challenges, streaks, social
                                      accountability, useful reminders

  Backend costs increase              Start with free-tier services and
                                      monitor usage

  Personal information is exposed     Strict permissions and
                                      database-level access control

  Media consumes storage              Local media storage where possible
                                      and controlled cloud uploads

  Scope becomes too large             Protect MVP boundaries and defer
                                      non-essential features
  -----------------------------------------------------------------------

------------------------------------------------------------------------

## 14. Product Principles

All future features and design decisions should follow these principles:

1.  **Accountability without control:** Friends can support each other,
    but users retain control of their devices and permissions.
2.  **Privacy by default:** Personal activities remain private unless
    users explicitly share them.
3.  **Productivity should feel rewarding:** Encourage progress through
    positive reinforcement, not guilt.
4.  **Reliability over gimmicks:** Alarm functionality must be
    dependable before adding more social features.
5.  **Simple first, scalable later:** Build a maintainable MVP rather
    than overengineering the first release.
6.  **User-controlled experiences:** Celebrations, reminders,
    notifications, and social visibility should be configurable.

------------------------------------------------------------------------

## 15. Final Product Definition

Uplift is a social productivity application built around trusted groups
called Circles.

It enables users to wake up together through shared alarms, maintain
consistency through reminders and nudges, complete personal and
collaborative tasks, and make productivity enjoyable through XP,
streaks, achievements, and friendly leaderboards.

Its most important differentiator is the combination of **remote
accountability, personal productivity, and social gamification** in one
experience.

The first release should focus on delivering these core experiences
reliably on Android, validating them with a small private beta, and
expanding only after real users demonstrate that Uplift helps them
become more consistent.

**Product Vision:** Grow together. Get things done.

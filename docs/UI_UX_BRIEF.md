# Uplift — UI/UX Design Brief

**Document Type:** UI/UX Design Brief and Visual Implementation Specification  
**Version:** 1.0  
**Product:** Uplift  
**Tagline:** Grow together. Get things done.  
**Platform:** Android first  
**Related Documents:** Uplift PRD v1.0, Uplift TRD v1.0, Uplift App Flow v1.0  
**Audience:** UI/UX designers, Android developers, and AI app-building agents  
**Status:** Recommended visual direction for MVP implementation

---

# 1. Purpose and Design Objectives

This document defines how Uplift should look, feel, and behave from a user experience and visual design perspective.

It establishes a consistent visual identity and design system that an AI app builder can follow without independently inventing styles for different screens.

The document covers:

- Design direction and brand personality.
- Colour palette and design tokens.
- Typography.
- Layout and spacing.
- Reusable UI components.
- Main navigation.
- Home dashboard structure.
- Feature-specific design guidance.
- Responsive and adaptive layouts.
- Accessibility.
- Motion and interaction feedback.
- Visual references.
- Implementation instructions.

This document must be used alongside the existing PRD, TRD, and App Flow Specification.

## 1.1 Product Understanding

Uplift is a social productivity application that helps people wake up together, complete tasks, maintain routines, and motivate each other through private groups called **Circles**.

The design must communicate three things:

1. Productivity should feel simple.
2. Social accountability should feel encouraging.
3. Users should always remain in control of their devices, privacy, and permissions.

Uplift should not look like a basic alarm clock, a conventional to-do list, or a social media application.

It should feel like a combination of a modern productivity tool and a friendly social companion.

## 1.2 Primary Design Goals

The interface should:

- Make daily productivity easy to understand.
- Make the next useful action obvious.
- Make social accountability feel natural.
- Make alarm management trustworthy and clear.
- Make productivity progress visually rewarding.
- Allow users to personalise their wake-up celebrations.
- Keep privacy and permission controls accessible.
- Provide a consistent experience across all application screens.

---

# 2. Design Direction

## 2.1 Recommended Design Concept: Calm Energy

The recommended visual direction for Uplift is **Calm Energy**.

The interface should be modern, minimal, friendly, and motivating without becoming childish or excessively playful.

The design should combine:

- The clarity of a productivity application.
- The warmth of a habit-building companion.
- The motivation of a private community.
- The reliability and precision of an alarm application.

### Desired Emotional Response

| Emotion | Intended experience |
|---|---|
| Encouraged | I can make progress today. |
| Supported | My friends are working towards their goals too. |
| In control | I decide who can contact me and what I share. |
| Rewarded | My progress is visible and worth celebrating. |
| Confident | I understand what the app is doing. |

## 2.2 Brand Personality

| Attribute | Desired expression | Avoid |
|---|---|---|
| Friendly | Warm copy, rounded surfaces, approachable layouts | Childish illustrations everywhere |
| Motivating | Progress indicators, milestones, positive feedback | Aggressive streak warnings |
| Social | Member avatars and shared progress | Public-feed overload |
| Trustworthy | Clear permissions and status labels | Ambiguous alarm states |
| Focused | Strong hierarchy and concise content | Excessive decoration |
| Modern | Clean typography and subtle motion | Unnecessary visual effects |

## 2.3 Design Principles

All screens should follow these principles.

**1. Progress over perfection**

Celebrate completed actions without shaming users for missed tasks or broken streaks.

**2. Clarity before decoration**

Important actions, information, and states must be immediately understandable.

**3. Consent must be visible**

Remote alarm permissions, privacy controls, and Circle sharing must never be hidden.

**4. One primary action per screen**

Every screen should make the most important next step obvious.

**5. Social, not noisy**

Social information should motivate users instead of overwhelming them.

**6. Reward meaningful activity**

Visual rewards should correspond to actual, validated productivity.

**7. Consistency across features**

The same button, card, input, and status component should look and behave consistently throughout the application.

## 2.4 Visual Styles to Avoid

Do not use:

- An overly childish or cartoon-heavy interface.
- A corporate enterprise dashboard aesthetic.
- Neon or cyberpunk colours.
- Excessive gradients on every card.
- Glassmorphism that reduces readability.
- Large illustrations that push important content below the fold.
- Red as the main brand colour.
- Constant animations and confetti.
- Too many different card shapes.
- Unlabelled icon-only controls for important actions.
- Decorative charts or fabricated productivity statistics.

---

# 3. Brand Identity

## 3.1 Brand Name

**Uplift**

## 3.2 Tagline

**Grow together. Get things done.**

## 3.3 Logo Direction

The logo should represent growth, progress, and upward movement.

Recommended concept:

- A simple upward-growth symbol.
- Rounded geometric shapes.
- Minimal construction.
- One or two solid colours.
- Works in a single colour.
- Recognisable at small sizes.
- Looks good on both light and dark backgrounds.

Avoid complex illustrations, detailed mascots, or logos that rely entirely on gradients.

The logo is not a prerequisite for implementing the application shell. A clean text wordmark and simple temporary symbol can be used until final brand assets are approved.

---

# 4. Colour System

## 4.1 Colour Philosophy

Use a restrained green-led palette.

Green communicates growth and progress. A muted lime accent provides energy and highlights positive actions.

Warm off-white backgrounds keep the application approachable rather than clinical.

Use colour semantically. Do not assign every feature a completely different colour.

## 4.2 Core Brand Palette

| Token | Hex | Intended use |
|---|---|---|
| `brand-900` | `#173B2D` | Main brand, strong headings, dark primary surfaces |
| `brand-800` | `#20513B` | Primary button pressed state |
| `brand-700` | `#2D6A4F` | Primary interactive elements |
| `brand-600` | `#39845F` | Selected icons and secondary emphasis |
| `brand-100` | `#E5F1E8` | Soft green containers |
| `brand-050` | `#F1F7F1` | Subtle green page and card tint |
| `accent-500` | `#B8D96B` | Highlight, progress accent, celebration details |
| `accent-200` | `#E5F2C6` | Light accent surfaces |

## 4.3 Light Theme Semantic Palette

| Token | Hex | Use |
|---|---|---|
| `background` | `#F7F8F4` | Main app background |
| `surface` | `#FFFFFF` | Cards, sheets, dialogs |
| `surface-subtle` | `#F0F3ED` | Secondary panels |
| `surface-selected` | `#E8F2E8` | Selected rows and chips |
| `text-primary` | `#17231D` | Main text |
| `text-secondary` | `#59665E` | Secondary labels |
| `text-tertiary` | `#78847C` | Hints and timestamps |
| `border` | `#DDE4DC` | Subtle borders and dividers |
| `border-strong` | `#B9C7BA` | Focus and strong separation |
| `icon-primary` | `#25382D` | Main icons |
| `icon-secondary` | `#66756B` | Secondary icons |
| `disabled` | `#A7B0A8` | Disabled content |
| `scrim` | `#101B14` | Modal background overlay |

## 4.4 Dark Theme Semantic Palette

Dark mode should be a considered theme, not a simple inversion of the light theme.

| Token | Hex | Use |
|---|---|---|
| `background` | `#101914` | App background |
| `surface` | `#19251E` | Cards and sheets |
| `surface-subtle` | `#202E26` | Secondary panels |
| `surface-selected` | `#263B2D` | Selected surfaces |
| `text-primary` | `#F0F5EF` | Main text |
| `text-secondary` | `#C0CCC1` | Secondary labels |
| `text-tertiary` | `#91A095` | Hints and timestamps |
| `border` | `#304137` | Dividers and outlines |
| `border-strong` | `#52685A` | Strong separation |
| `brand-primary` | `#91C9A2` | Primary actions and highlights |
| `brand-on-primary` | `#102218` | Text on primary button |
| `accent` | `#C5E58B` | Progress and celebration accent |
| `error` | `#FFB4AB` | Error states |

## 4.5 Semantic Status Colours

Status colour must always be accompanied by text and, where useful, an icon.

| Status | Light Theme Colour | Meaning |
|---|---|---|
| Success | `#287A4B` | Saved, completed, confirmed |
| Success container | `#E4F3E8` | Positive status background |
| Warning | `#946200` | Needs attention or approaching limit |
| Warning container | `#FFF2D2` | Caution background |
| Error | `#B3261E` | Failed, denied, destructive issue |
| Error container | `#FCE8E6` | Error background |
| Information | `#315F83` | Informational status |
| Information container | `#E7F1F8` | Informational background |

Use corresponding accessible values in dark mode.

Do not use low-contrast pastel text on white surfaces.

## 4.6 Colour Application Rules

- Primary call-to-action: brand green.
- Positive progress: brand green or accent lime.
- Celebration accent: lime with brand green.
- Destructive action: semantic error colour, used sparingly.
- Warning: amber, not red.
- General content: neutral surfaces.
- Do not colour every Circle, task, or card differently.
- Charts must include labels or patterns so colour is not the only signal.
- Test actual text/background pairs for WCAG AA contrast before shipping.

---

# 5. Typography

## 5.1 Font Recommendation

**Primary font:** Inter  
**Fallback:** Android system sans-serif.

Inter is recommended because it is legible, neutral, and works well for productivity dashboards, compact labels, and numerical progress.

If the app builder cannot load Inter reliably, use the Android system sans-serif.

Do not mix multiple font families.

## 5.2 Typography Scale

Use a consistent type scale.

The following sizes are starting recommendations in Android `sp` units.

| Style Token | Size | Weight | Line Height | Typical Use |
|---|---:|---|---:|---|
| `displayLarge` | 32 sp | Bold | 38 sp | Rare hero headline or onboarding |
| `headlineLarge` | 28 sp | SemiBold | 34 sp | Main dashboard greeting |
| `headlineMedium` | 24 sp | SemiBold | 30 sp | Screen title or feature heading |
| `headlineSmall` | 20 sp | SemiBold | 26 sp | Section/card heading |
| `titleLarge` | 18 sp | SemiBold | 24 sp | Card title |
| `titleMedium` | 16 sp | SemiBold | 22 sp | List row title |
| `bodyLarge` | 16 sp | Regular | 24 sp | Main body content |
| `bodyMedium` | 14 sp | Regular | 20 sp | Descriptions and supporting copy |
| `bodySmall` | 12 sp | Regular | 16 sp | Metadata and timestamps |
| `labelLarge` | 14 sp | Medium | 20 sp | Button label |
| `labelMedium` | 12 sp | Medium | 16 sp | Chips and compact labels |

## 5.3 Typography Rules

- Use sentence case for screen titles and buttons.
- Avoid all-caps labels except very short category markers where necessary.
- Use tabular numerals for alarm times, XP, and timers where supported.
- Use medium or semi-bold weight for hierarchy rather than making every heading very bold.
- Keep body copy short, especially during alarm setup and permission flows.
- Do not shrink text to force long content onto one line.
- Wrap or truncate text with an accessible full label.
- Respect Android font scaling.
- Layouts must remain usable at larger accessibility text sizes.

---

# 6. Layout and Spacing System

## 6.1 Grid System

Use a 4 dp base spacing grid.

| Token | Value | Typical Use |
|---|---:|---|
| `space-1` | 4 dp | Tiny icon/text gap |
| `space-2` | 8 dp | Compact internal gap |
| `space-3` | 12 dp | Small component gap |
| `space-4` | 16 dp | Standard content spacing |
| `space-5` | 20 dp | Card and section spacing |
| `space-6` | 24 dp | Page horizontal padding or section gap |
| `space-8` | 32 dp | Major section separation |
| `space-10` | 40 dp | Large visual separation |
| `space-12` | 48 dp | Hero spacing |

## 6.2 Screen Margins

- Standard phone horizontal page padding: 20 dp.
- Compact phone minimum horizontal padding: 16 dp.
- Standard vertical section spacing: 20–24 dp.
- Card internal padding: 16 dp.
- Large hero card padding: 20 dp.
- Form field vertical gap: 16 dp.
- Use scrollable content rather than compressing cards to fit the first viewport.

## 6.3 Corner Radius

| Token | Value | Use |
|---|---:|---|
| `radius-xs` | 8 dp | Small chips and compact controls |
| `radius-sm` | 12 dp | Inputs and small cards |
| `radius-md` | 16 dp | Standard cards |
| `radius-lg` | 20 dp | Featured cards and bottom sheets |
| `radius-xl` | 24 dp | Large hero surfaces |
| `radius-pill` | Full | Chips and badges |

Use rounded rectangles consistently.

Avoid mixing sharp square cards with very rounded buttons without a reason.

## 6.4 Elevation and Borders

- Prefer subtle tonal separation and thin borders over heavy shadows.
- Standard cards may use a 1 dp border.
- Use very light elevation only for floating controls, menus, and overlays.
- Do not add shadows to every container.
- Dialogs and sheets should be visually distinct from the background without an exaggerated drop shadow.

## 6.5 Content Width

- On phones, use the full available width minus margins.
- On tablets and foldables, cap readable content width.
- Use two-column layouts only where useful.
- Forms should not stretch across the full width of a large screen.
- Keep alarm controls centred and prominent.

---

# 7. Component Design System

All screens should be built from reusable components.

An AI builder must implement these as shared components rather than restyling them independently on every screen.

## 7.1 Buttons

### Primary Button

- Filled brand green.
- White/light text in light theme.
- Dark text on light-green primary in dark theme, according to theme tokens.
- Height: 52–56 dp.
- Corner radius: 14–16 dp.
- Label: 14–16 sp, medium or semi-bold.
- Full width for main form actions.
- Optional leading icon only when it improves recognition.

### Secondary Button

- Tonal light-green or neutral surface.
- Brand-coloured text.
- Same height and shape as primary.

### Tertiary/Text Button

- No filled background.
- Brand-coloured text.
- Used for low-emphasis actions such as Learn More or Forgot Password.

### Destructive Button

- Error-coloured text or filled error container depending on risk.
- Used for delete, revoke, block, and destructive actions.
- Never style a routine action as destructive.

### Icon Button

- Minimum 48 dp interaction target.
- Accessible content description.
- Used for app-bar actions, close, back, overflow, play/pause, and mute.
- Critical actions must not be icon-only.

### Button States

Every button must support:

- Default.
- Pressed.
- Focused.
- Disabled.
- Loading.

Use a success state only when it represents a meaningful temporary state.

While loading, prevent duplicate activation and show an inline spinner without changing the button's meaning.

## 7.2 Text Fields

- Approximate height: 56 dp for single-line fields.
- Choose one label pattern: floating label or label above the field.
- Rounded 12–14 dp corners.
- Neutral outline at rest.
- Brand outline/focus ring while focused.
- Error text below the field.
- Clear optional/required status.
- Password fields include a visibility toggle.
- Numeric alarm/challenge inputs should open a suitable numeric keyboard.
- Use appropriate input types for email, numbers, and time.

## 7.3 Cards

Create a small card family.

**1. Standard Card**

- White or theme surface.
- 1 dp border.
- 16 dp radius.

**2. Featured Card**

- Slightly tinted brand surface.
- 20 dp radius.
- Reserved for next alarm or important dashboard content.

**3. Interactive Card**

- Standard card with pressed feedback and full-card interaction semantics.

**4. Status Card**

- Neutral surface.
- Status icon.
- Title.
- Supporting text.
- Optional action.

**5. Empty-State Card**

- Icon or illustration.
- Short explanation.
- One call-to-action.

Avoid nesting cards inside cards. Use spacing and dividers within an existing card.

## 7.4 Chips and Badges

- Rounded pill.
- 12 sp medium label.
- Compact padding.
- Used for task priority, alarm type, filters, and status.
- Use neutral chips by default.
- Status chips include text, not only a coloured dot.

Examples:

- Personal
- Remote
- Scheduled
- Waiting
- Completed
- High Priority

Do not use badges as decoration on every card.

## 7.5 List Rows

- Minimum height: 64 dp for standard rows.
- Avatar/icon on the left.
- Main title and optional supporting text.
- Trailing status/action on the right.
- Entire row tappable only when it has a clear primary action.
- Use a separate checkbox/button when the row contains multiple actions.
- Provide a pressed state and clear separators where needed.

## 7.6 Avatars

Recommended sizes:

- 32 dp.
- 40 dp.
- 48 dp.

Use initials when no avatar exists.

Do not use random stock faces.

Overlapping avatar groups are permitted only for small member previews.

Provide an accessible name for each avatar.

Avoid online presence indicators because real-time presence is not an MVP requirement.

## 7.7 Progress Indicators

- Use thin linear bars for task and challenge progress.
- Use circular progress only for a single prominent metric.
- Always pair progress with numeric or text context.
- Use brand green for earned progress and a neutral track.
- Do not use incomplete circles as ambiguous decoration.

## 7.8 Switches and Checkboxes

- Use native Material 3 control patterns.
- Place labels and descriptions next to the control.
- Keep save behaviour explicit and consistent.
- For high-impact preferences, such as remote alarms, sharing, and Sleep Shield, show explanatory text.
- Show a clear saved state.
- Destructive changes may require confirmation.

## 7.9 Dialogs and Bottom Sheets

Use dialogs for:

- Confirming destructive actions.
- Confirming alarm cancellation.
- Confirming access revocation.
- Important one-step confirmations.

Use bottom sheets for:

- Filters.
- Quick selection.
- Context menus.
- Short member/media selection where appropriate.

Every modal must have:

- Clear title.
- Short explanation.
- Explicit primary and secondary actions.
- Dismiss behaviour.
- Accessible focus order.

## 7.10 Snackbars and Inline Feedback

Use snackbars for short success messages such as:

- Task added.
- Invite link copied.
- Nudge sent.

Use inline status for persistent or important states such as:

- Waiting for recipient device.
- Sync pending.
- Exact alarm permission is off.

Do not use a snackbar as the only indication of a critical alarm or permission state.

## 7.11 Skeletons and Loading Indicators

- Use skeleton placeholders shaped like the content being loaded.
- Do not animate every skeleton aggressively.
- Use local progress indicators for button actions.
- Maintain layout dimensions to reduce visual jumps.

## 7.12 Empty States

Every empty state must include:

1. A clear statement of what is currently missing.
2. A short reason or context.
3. One useful next action.
4. No fake activity or fake metrics.

Illustration style should use simple geometric shapes or restrained line illustrations.

Empty-state artwork should not be required for the screen to function.

---

# 8. Main Navigation and Application Shell

## 8.1 Bottom Navigation

Uplift has five primary destinations:

1. Home.
2. Circles.
3. Tasks.
4. Activity.
5. Profile.

### Visual Treatment

- Bottom navigation surface uses the main surface colour.
- Selected destination uses a soft green indicator/container.
- Selected icon and text use the brand colour.
- Unselected destinations use secondary text and icons.
- Icon and text labels should both be visible on phones.
- Respect Android system navigation insets.
- Avoid distracting animated pills that shift the layout.

### Navigation Behaviour

- Keep the selected state clear.
- Preserve nested navigation and scroll positions where possible.
- Hide bottom navigation on alarm ringing and wake-up challenge screens.
- Show a global Inbox icon in the top app bar.

## 8.2 App Bar

- Standard app bar height follows Material 3 guidance.
- Left side: screen title or back arrow and title.
- Right side: Inbox action on root screens; overflow only when relevant.
- Avoid crowded app bars with several icons.
- Screen titles should be concise.
- Use consistent scroll behaviour.

---

# 9. Home Dashboard Design

The Home dashboard is the most important everyday screen.

It should answer four questions quickly:

1. What is happening today?
2. What is my next alarm?
3. What should I do next?
4. How am I progressing with my Circle?

## 9.1 Recommended Dashboard Structure

### Section 1: Greeting Header

Display:

- Greeting such as Good Morning or Welcome Back.
- User's display name.
- Current date in smaller secondary text.
- Inbox icon in the app bar.

Do not generate motivational quotes on every visit. The greeting should remain calm and concise.

### Section 2: Daily Progress Summary

Display a compact card or summary row containing:

- Tasks completed versus tasks due today.
- XP earned today.
- Current streak, if one exists.

Users should understand these numbers without opening another screen.

### Section 3: Next Alarm Card

This should be the most visually prominent card on Home.

Show:

- Time in large tabular numerals.
- Alarm label.
- Personal or Remote chip.
- Date or repeat information.
- Clear alarm status.

Actions:

- View Alarm.
- Set Alarm when no alarm exists.

Visual treatment:

- Soft green-tinted surface.
- Strong contrast for the time.
- Small alarm icon or simple line icon.
- Avoid huge gradients or decorative clock illustrations.

### Section 4: Quick Actions

Use a two-column grid of compact actions.

Recommended actions:

- Set Alarm.
- Ask a Friend to Wake Me.
- Add Task.
- Send a Nudge.

Each tile should have:

- Simple icon.
- Short label.
- Neutral surface.
- Subtle green pressed state.
- Accessible touch target.

On compact screens, use a horizontal scroll row or a two-column grid without clipping.

### Section 5: Today's Tasks

Show a short preview of active due tasks.

Each task should contain:

- Checkbox.
- Task title.
- Due time or priority where relevant.
- Optional Personal/Shared indicator.

Show a small number of tasks followed by a View All link.

### Section 6: Circle Activity

Show recent relevant activity from the user's Circles.

Each item may contain:

- Member avatar.
- Short event description.
- Timestamp.
- Circle label where relevant.

Do not show private task titles or activities the user has not chosen to share.

### Section 7: Daily Challenge

Show this section only when an actual challenge is active.

Display:

- Challenge title.
- Progress.
- XP reward.
- View Challenge action.

If no challenge is available, omit the section rather than leaving a large blank panel.

## 9.2 Dashboard Visual Hierarchy

Priority order:

1. Next alarm.
2. Daily progress.
3. Quick actions.
4. Today's tasks.
5. Circle activity.
6. Optional challenge.

Do not place the entire dashboard inside one large card.

Use a clear page background and separate content surfaces.

## 9.3 New User Dashboard

For a new user:

- Show a friendly welcome.
- Explain the first useful step.
- Provide Create Circle and Join Circle actions.
- Provide Set Alarm action.
- Do not show zero-filled charts or fake progress.
- Use a concise setup checklist if onboarding is incomplete.

## 9.4 Dashboard States

**Loading**

- Skeleton for progress.
- Skeleton for next alarm.
- Skeleton for tasks.
- Skeleton for Circle activity.

**Empty**

Show the appropriate prompt when the user has no alarms, tasks, or Circles.

**Partial error**

Only the failed section should show Retry.

**Offline**

Show last-synced content with a subtle offline indicator where appropriate.

**Success**

Update counts and cards after validated changes.

---

# 10. Feature-Specific Visual and UX Guidance

## 10.1 Authentication and Onboarding

### Style

- Minimal.
- Reassuring.
- Low-distraction.
- One main action per page.
- Avoid decorative multi-step forms.
- Keep the logo and tagline visible without making them oversized.

### Layout

1. Top logo/brand.
2. Page title and short description.
3. Form fields.
4. Primary call-to-action.
5. Secondary navigation link.
6. Terms and privacy links at the bottom.

### UX Rules

- Avoid asking for alarm, notification, gallery, or contacts permissions during registration.
- Ask for each permission only when the user starts the relevant feature.
- Use onboarding progress only when it reflects real steps.
- Allow users to skip optional profile photo and preferences.

## 10.2 Circles

### Circle List

Use a clean list of Circle cards.

Each card may contain:

- Circle icon/image.
- Name.
- Member count.
- Small avatar stack.
- Recent activity snippet.

Primary actions:

- Create Circle.
- Join Circle.

### Circle Detail

Recommended layout:

1. Circle header.
2. Member preview.
3. Quick action row.
4. Shared lists preview.
5. Recent shared activity.
6. Leaderboard preview.

Do not present Circle Detail as a social media feed.

It is a shared productivity space.

### Members

- Simple rows with avatar, name, role, and contextual action.
- Clearly label owners and admins.
- Do not show private account data.

### Invitation

- Display invite link/code in a readable surface.
- Copy and Share buttons should be distinct.
- Explain expiry and usage limits if they exist.
- Show confirmation after copying.

## 10.3 Alarms

Alarm experiences require the strongest clarity and safety.

### Alarm List

- Group Upcoming and Past.
- Time is the strongest text element.
- Show Personal/Remote labels.
- Show clear status labels.
- Keep edit/cancel actions in the details screen or contextual menu.

### Alarm Editor

- Time picker should be prominent.
- Date and repeat options grouped logically.
- Advanced options, such as confirmation and follow-up, should be in a separate section.
- Show a clear summary before saving.
- Do not bury permission requirements.

### Remote Alarm Editor

- Show recipient identity at the top.
- Explicitly state that the recipient's device will schedule the alarm.
- Show selected time and time zone.
- Only offer recurring options if the recipient has authorised them.
- The primary button must say **Send Alarm Request**, not Set Alarm.

This is important because local scheduling has not yet been confirmed.

### Remote Alarm Status

Use a timeline or structured status card:

1. Request sent.
2. Device received, if acknowledged.
3. Alarm scheduled locally.
4. Alarm completed, confirmed, or unconfirmed.

Do not visually mark a pending request as successful.

Use neutral blue/grey for waiting states and green only for confirmed scheduling.

### Alarm Ringing

- Full-screen presentation.
- Very high readability.
- Large time.
- Large Confirm Wake-Up primary action.
- Large and clearly accessible Stop Alarm action.
- No bottom navigation.
- No unrelated menus.
- Do not use a puzzle as the only way to stop the alarm.
- Avoid small close icons.

### Wake-Up Challenge

- One question at a time.
- Large numeric input.
- High-contrast Submit button.
- Stop Alarm remains accessible.
- Correct/incorrect feedback includes text and icon, not colour alone.
- Keep the screen calm.
- Avoid flashing or shaking animations.

### Celebration

- Media is the visual hero.
- Keep playback controls visible and obvious.
- Audio is user-controlled.
- Show a short positive message.
- Do not automatically post to Circles.
- If media fails, show a designed fallback rather than a broken media frame.

## 10.4 Tasks

### Task Hub

- Segmented switch: My Tasks / Shared Lists.
- Clear sections: Today, Upcoming, Completed.
- Compact, scannable task rows.

### Task Creation

- Title first.
- Due date and priority next.
- Personal/shared scope clearly labelled.
- If shared, display the selected list and members.
- Never imply a personal task is shared.

### Shared List

- Show list progress and member avatars.
- Make task assignment clear.
- Keep Add Task prominent.
- Do not turn task comments into a full chat interface.

## 10.5 Nudges and Reminders

- Nudge templates should be friendly and quick to select.
- Use lightweight notification styling.
- Done and Later response actions should be simple and equally understandable.
- Scheduled reminders should look like settings/list entries, not alarm cards.
- Never display a nudge as a full-screen alarm.

## 10.6 Activity and Gamification

- Display XP as a useful metric, not the only measure of success.
- Keep levels and streaks secondary to meaningful actions.
- Use restrained celebratory animation for a newly earned achievement.
- Daily/weekly leaderboards should be readable and private to the Circle.
- Do not use shame-based red states for low points or broken streaks.
- Never visually represent users as failures.

## 10.7 Profile and Settings

- Profile should show clear identity and a compact progress summary.
- Settings should use grouped lists with simple labels and one-line descriptions.
- High-impact privacy and alarm controls must have explanatory text.
- Separate Sleep Shield, Trusted Contacts, and Celebration Preferences.
- Do not hide these settings several levels deep.
- Make enabled/disabled states clear.
- Account deletion must be deliberate and visually distinct from normal settings.

---

# 11. Responsive and Adaptive Design

The first release is Android phone-first, but the layout must adapt to different screen sizes and foldables.

## 11.1 Compact Phones

For narrow devices:

- Use 16 dp page margins.
- Use a single-column layout.
- Stack card content vertically.
- Use horizontally scrolling quick actions only if a grid becomes cramped.
- Keep primary form actions full width.
- Avoid two-column dashboards if text becomes truncated.
- Ensure the keyboard does not cover the focused field or Save button.

## 11.2 Standard Phones

For typical phone widths:

- Use 20 dp page margins.
- Use one main content column.
- Use a two-column quick-action grid.
- Allow cards to contain compact horizontal rows.
- Keep bottom navigation labels visible.

## 11.3 Large Phones and Foldables

- Increase outer margins moderately.
- Cap readable content width.
- Use two-column layouts only for independent sections such as tasks and Circle summary.
- Keep the primary alarm card prominent.
- Use adaptive navigation if the viewport becomes tablet-sized.
- Do not stretch forms to full tablet width.

## 11.4 Tablets

Recommended layout:

- Navigation rail or adaptive navigation for sufficiently wide windows.
- Main content capped around a comfortable reading width.
- Optional secondary panel for selected detail/context.
- Two-column dashboard where information is independent.
- Alarm ringing remains a single-focus screen.

## 11.5 Orientation

- Support portrait as default.
- Important forms should remain usable in landscape.
- Alarm ringing should remain readable in either orientation if supported by the Android activity.
- Avoid layouts that rely on fixed height.

## 11.6 Keyboard and System Insets

- Respect status bar, navigation bar, cutouts, and gesture insets.
- Scroll focused fields into view when the keyboard opens.
- Ensure bottom CTAs remain reachable.
- Avoid placing critical alarm controls beneath system navigation affordances.

---

# 12. Motion, Feedback, and Haptics

## 12.1 Motion Principles

Motion should explain state changes, not decorate every interaction.

Recommended timing:

- 150–250 ms for simple navigation and component feedback.
- 200–300 ms for bottom sheets and card expansion.
- Restrained success animation for confirmed wake-up or achievements.
- Smooth progress changes after task completion.

Avoid:

- Constant bouncing.
- Long intro animations.
- Repeated flashing.
- Confetti for every checkbox.
- Motion that delays alarm controls.

## 12.2 Haptics

Use light haptic feedback for:

- Successful primary actions.
- Checkbox completion.
- Alarm confirmation.
- Important toggle changes where helpful.

Do not use frequent or intense vibration for routine navigation.

Alarm vibration is a separate configurable device behaviour.

## 12.3 Reduced Motion

Respect system animation preferences where practical.

All information and state changes must remain understandable without animation.

---

# 13. Accessibility Requirements

Accessibility must be part of the design from the beginning.

## 13.1 Visual Accessibility

- Meet WCAG 2.2 AA contrast targets for text and interactive components where applicable.
- Do not use colour alone to communicate status.
- Support system font scaling.
- Use readable body text.
- Avoid sub-12 sp text for essential content.
- Provide clear focus states.

## 13.2 Touch Accessibility

- Target at least 48 dp interaction areas for important controls.
- Keep Stop Alarm and Confirm Wake-Up visually and spatially distinct.
- Avoid small adjacent destructive and positive buttons.
- Maintain sufficient spacing between controls.

## 13.3 Screen Readers

- Give icon-only controls meaningful content descriptions.
- Use semantic headings and logical reading order.
- Announce changes such as task completion, alarm status, and errors appropriately.
- Avoid repeating redundant decorative content.
- Ensure progress indicators expose their values.

## 13.4 Cognitive Accessibility

- Use plain language.
- Avoid technical jargon in user-facing UI.
- Keep one clear primary action.
- Use consistent labels across screens.
- Break complex permission setup into short steps.
- Explain consequences before destructive or privacy-impacting actions.

---

# 14. Copywriting and Content Tone

## 14.1 Voice

Uplift's voice should be:

- Warm.
- Direct.
- Encouraging.
- Respectful.
- Brief.
- Never patronising.

## 14.2 Example Copy

| Situation | Recommended Copy |
|---|---|
| New user | Let's make today count. |
| No tasks | Nothing on your list yet. |
| Task completed | Nice work. One more step forward. |
| Missed confirmation | Alarm stopped. Your wake-up wasn't confirmed. |
| Remote alarm waiting | Waiting for their device to schedule the alarm. |
| Remote alarm scheduled | Alarm scheduled on their device. |
| Permission disabled | Remote alarms are paused. You can turn them back on anytime. |
| Empty Circle | Progress feels better together. Invite your people. |
| Streak ended | A fresh start is always possible. |
| Celebration saved | Your wake-up celebration is ready. |
| Network failure | Couldn't connect. Your changes are still here. Try again. |

## 14.3 Copy Rules

- Avoid guilt-based language.
- Never say You failed or You let everyone down.
- Never say Your friend will wake up when the device has only confirmed scheduling.
- Distinguish Request Sent, Scheduled, Ringing, and Confirmed.
- Never imply that Circle members can directly control another person's device.
- Use Stop Alarm and Confirm Wake-Up as separate actions.

---

# 15. Visual Reference Direction

These are reference products for specific design qualities, not templates to copy.

Uplift must retain its own identity, information architecture, copy, and visual assets.

| Reference | What to Learn From It | What Not to Copy |
|---|---|---|
| Todoist | Clear task hierarchy, compact lists, fast task entry | Exact brand palette or complete navigation |
| Finch | Warm encouragement, gentle progress feedback, personalisation | Heavily pet/character-led identity |
| Strava | Group motivation, activity summaries, social progress | Public-feed-first behaviour or intense competition |
| Headspace | Calm colour use, generous spacing, approachable illustrations | Meditation-focused illustration language |
| Alarmy | Clear alarm-time hierarchy and focused alarm interaction | Punishing or obstructive dismissal patterns |
| Material 3 | Android-native component behaviour, accessibility, adaptive layouts | Default styling without Uplift customisation |

## 15.1 Moodboard Keywords

Use these keywords when generating or selecting visual assets:

- Calm energy.
- Fresh growth.
- Friendly accountability.
- Soft natural green.
- Warm neutral surfaces.
- Clean geometric layouts.
- Rounded but controlled shapes.
- Small moments of celebration.
- Trustworthy controls.
- Light editorial typography.

## 15.2 Illustration and Imagery

- Prefer simple custom geometric illustrations or restrained line art.
- Use genuine user-selected media for wake-up celebrations.
- Do not use random stock photography as primary dashboard decoration.
- Built-in memes, GIFs, and media must be curated and appropriately licensed.
- Illustrations should support comprehension, especially in empty states and onboarding.
- Avoid decorative imagery in alarm execution screens.

## 15.3 Iconography

- Use one consistent icon family, preferably Material Symbols or a consistent Lucide set.
- Use outlined icons for most neutral navigation and actions.
- Use filled/strong icons for selected navigation and key active states.
- Do not mix unrelated icon styles.
- Use text labels for important actions.
- Do not use emoji as the primary UI icon system.
- Emoji may appear inside user content or celebration media.

---

# 16. Design Tokens for the AI App Builder

The implementation must define central design tokens instead of scattering raw values across screens.

Suggested token structure:

~~~kotlin
// Illustrative token names; adapt to the project's Compose theme.
object UpliftColorTokens {
    val Brand900 = Color(0xFF173B2D)
    val Brand800 = Color(0xFF20513B)
    val Brand700 = Color(0xFF2D6A4F)
    val Brand100 = Color(0xFFE5F1E8)
    val Brand050 = Color(0xFFF1F7F1)
    val Accent500 = Color(0xFFB8D96B)

    val LightBackground = Color(0xFFF7F8F4)
    val LightSurface = Color(0xFFFFFFFF)
    val LightTextPrimary = Color(0xFF17231D)
    val LightTextSecondary = Color(0xFF59665E)
    val LightBorder = Color(0xFFDDE4DC)

    val DarkBackground = Color(0xFF101914)
    val DarkSurface = Color(0xFF19251E)
    val DarkTextPrimary = Color(0xFFF0F5EF)
    val DarkTextSecondary = Color(0xFFC0CCC1)
}

object UpliftSpacing {
    const val xxs = 4
    const val xs = 8
    const val sm = 12
    const val md = 16
    const val lg = 20
    const val xl = 24
    const val xxl = 32
}

object UpliftRadius {
    const val small = 12
    const val medium = 16
    const val large = 20
    const val extraLarge = 24
}
~~~

The code is an illustrative mapping of this brief.

The final implementation should use the project's actual Compose theme and Material 3 APIs.

### Token Rules

- Create light and dark colour schemes centrally.
- Create typography centrally.
- Create spacing and shape tokens centrally.
- Do not hardcode arbitrary green shades screen by screen.
- Do not assume every token combination automatically meets contrast requirements.
- Use semantic roles such as primary, surface, error, and onSurface in components.

---

# 17. Required Reusable UI Components

Build shared components before implementing every feature screen.

| Component | Responsibility |
|---|---|
| `UpliftAppScaffold` | Shared app shell, app bar, bottom navigation, insets |
| `UpliftTopBar` | Consistent title, back, inbox, overflow |
| `UpliftBottomNavigation` | Five primary destinations |
| `UpliftPrimaryButton` | Primary CTA |
| `UpliftSecondaryButton` | Secondary CTA |
| `UpliftTextButton` | Low-emphasis action |
| `UpliftTextField` | Consistent input and validation |
| `UpliftCard` | Standard surface/card |
| `UpliftFeaturedCard` | High-emphasis dashboard card |
| `UpliftStatusChip` | Alarm/task/member state |
| `UpliftAvatar` | Person identity and fallback initials |
| `UpliftAvatarGroup` | Small member preview |
| `UpliftProgressBar` | Task/challenge progress |
| `UpliftSectionHeader` | Section title and optional action |
| `UpliftEmptyState` | Empty content and next action |
| `UpliftErrorState` | Error message and retry |
| `UpliftLoadingSkeleton` | Loading placeholder |
| `UpliftConfirmDialog` | Destructive/important confirmation |
| `UpliftPermissionCard` | Permission explanation and status |
| `UpliftTaskRow` | Task list item |
| `UpliftAlarmRow` | Alarm list item |
| `UpliftCircleCard` | Circle summary |
| `UpliftMemberRow` | Circle member |
| `UpliftNudgeTemplateCard` | Quick nudge choice |
| `UpliftCelebrationPlayer` | Image/GIF/video/audio presentation |

Every reusable component must support:

- Light and dark themes.
- Loading and disabled states where relevant.
- Accessibility semantics.
- Consistent spacing.
- Responsive width.
- Preview or screenshot testing where practical.

---

# 18. Screen Design Checklist for the AI App Builder

Detailed routes and interactions are defined in the App Flow Specification.

Apply the following visual treatment to each screen group.

| Screen Group | Required Visual Treatment |
|---|---|
| Welcome/Auth | Minimal, reassuring, centred content, clear primary CTA |
| Onboarding | Short cards, accurate progress, skippable optional setup |
| Home | Strong next-alarm card, daily progress, quick actions, tasks, Circle updates |
| Inbox | Compact list, unread distinction, category filters |
| Alarm List | Time-first rows, explicit Personal/Remote and status chips |
| Alarm Editor | Prominent time selection, grouped repeat/confirmation/follow-up settings |
| Remote Alarm Flow | Recipient identity, permission awareness, request/scheduled distinction |
| Ringing | Full-screen, large time, clear Confirm and Stop controls |
| Wake Challenge | Single question, large numeric input, Stop remains accessible |
| Celebration | Media-led, user-controlled audio, no forced sharing |
| Circle List | Circle identity, member count, activity snippet |
| Circle Detail | Header, members, quick actions, shared lists, activity, leaderboard |
| Tasks | Segmented My Tasks/Shared Lists, scannable task rows |
| Task Editor | Title first, clear private/shared scope, simple due/priority controls |
| Nudges | Friendly templates, lightweight send/response flow |
| Activity | XP and progress summaries, calm achievements, Circle leaderboard |
| Profile | Identity, compact progress, settings access |
| Settings | Grouped list, clear descriptions, important privacy controls |
| Sleep Shield | Explicit master control, limits, quiet windows, pending alarms |
| Trusted Contacts | Clear authorised/not-authorised state and revocation |
| Celebration Settings | Global default, Circle overrides, preview and audio control |

---

# 19. Interaction Rules and Design Acceptance Criteria

## 19.1 Global Interaction Rules

- Every visible button must have a real action.
- Do not display dead controls or decorative toggles.
- Use consistent back behaviour.
- Preserve typed content after recoverable errors.
- Disable duplicate submissions while a request is in progress.
- Show clear feedback after changes.
- Do not use colour alone for state.
- Do not automatically share private user activity.
- Do not autoplay unexpected audio.
- Never hide a user's ability to stop an alarm.

## 19.2 Alarm-Specific Acceptance Criteria

- The ringing screen is visually distinct from normal app screens.
- Time and alarm label are immediately readable.
- Confirm and Stop actions are both visible and accessible.
- Stop Alarm never requires a challenge.
- Remote request pending is visually different from scheduled.
- Only recipient-device confirmation permits the Scheduled success state.
- Unconfirmed wake-up is not styled as successful confirmation.
- No XP is displayed as earned until the backend validates the event.
- Permission failures explain what is unavailable and how to fix it.

## 19.3 Privacy-Specific Acceptance Criteria

- Private tasks are never visually implied to be Circle-visible.
- Circle membership and trusted alarm permission remain separate.
- Sharing status is visible where relevant.
- Revoked access is reflected clearly.
- User-selected media sharing requires explicit action.
- No public social feed or global leaderboard appears in MVP.

## 19.4 Overall Visual Acceptance Criteria

The design is ready for implementation when:

1. Light and dark theme tokens are defined.
2. Type scale and spacing are centralised.
3. Buttons, fields, cards, chips, rows, dialogs, and empty/error states are reusable.
4. The five-tab app shell is consistent.
5. Home hierarchy is clear at common phone sizes.
6. Alarm flows are accessible and safety-first.
7. Every screen in the App Flow has a consistent visual treatment.
8. Compact and large layouts have been checked.
9. Screen reader labels and font scaling have been tested.
10. No deferred feature has a dead placeholder screen.

---

# 20. Recommended Design and Build Sequence

Follow this sequence to avoid creating screens with inconsistent styling.

1. Define brand mark/wordmark and design tokens.
2. Implement light and dark Material 3 theme.
3. Build typography, spacing, shapes, and icon rules.
4. Build shared buttons, fields, cards, chips, rows, dialogs, and state components.
5. Build app shell and bottom navigation.
6. Design and implement Welcome, Login, Sign Up, and Profile Setup.
7. Design and implement Home dashboard.
8. Design Circle list/detail/member screens.
9. Design Tasks hub and task editor.
10. Design alarm list/editor/details.
11. Design remote alarm permission and status states.
12. Design ringing, wake-up challenge, and celebration screens.
13. Design Activity, XP, achievements, challenges, and leaderboard.
14. Design Settings, Sleep Shield, Trusted Contacts, and Privacy.
15. Run accessibility, responsive, and interaction reviews on real devices.

Do not build every screen with unrelated styling and attempt to unify it at the end.

Build the shared design system first.

---

# 21. Final Design Direction

Uplift should look like a calm, modern, green-led social productivity application.

It should make:

- Daily progress visible.
- Circles feel welcoming.
- Tasks easy to manage.
- Celebrations personal.
- Alarm controls clear and reliable.
- Privacy controls accessible.

The intended balance is:

| Design Area | Relative Priority |
|---|---:|
| Focused productivity | 60% |
| Social motivation | 25% |
| Delight and celebration | 15% |

These percentages are a visual prioritisation guide, not literal screen-area measurements.

## Final Design Principle

**Uplift should make productivity feel lighter without making important actions feel less serious.**

**Grow together. Get things done.**
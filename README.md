# Uplift

**Grow together. Get things done.**

Uplift is an Android-first social productivity application built around private groups called **Circles**. Friends and family can schedule shared/remote alarms with explicit consent, protect their rest with **Sleep Shield**, confirm waking up safely, enjoy personalised celebrations, collaborate on tasks, send lightweight nudges, and compete on private Circle leaderboards.

---

## Documentation

All product, UX, technical, and backend specifications live in [`docs/`](docs/):

- [Product Requirements Document (PRD)](docs/PRD.md)
- [Technical Requirements Document (TRD)](docs/TRD.md)
- [App Flow & Screen Specification](docs/APP_FLOW.md)
- [UI/UX Design Brief (Calm Energy)](docs/UI_UX_BRIEF.md)
- [Database Schema & Security Specification](docs/DATABASE_SCHEMA.md)
- [Implementation Plan](docs/IMPLEMENTATION_PLAN.md)

---

## Technology Stack (MVP)

| Layer | Technology |
|---|---|
| Language & UI | Kotlin + Jetpack Compose (Material 3) |
| Architecture | Single-module (`:app`) modular monolith, UDF MVVM + Domain/Data/Platform layers |
| DI & Async | Hilt, Kotlin Coroutines & Flow |
| Navigation | Navigation Compose (type-safe routes) |
| Local Persistence | Room + DataStore (WorkManager for sync outbox) |
| Alarm Scheduling | Android `AlarmManager` (`SCHEDULE_EXACT_ALARM` only) |
| Backend (Stage 3+) | Supabase (Auth, PostgreSQL + RLS, Edge Functions, Storage, Realtime) |
| Push (Stage 3+) | Firebase Cloud Messaging (FCM data-only messages) |
| Media (Stage 7+) | Android Photo Picker (image/GIF/video), `ACTION_OPEN_DOCUMENT` (`audio/*`), Media3, Coil 3 |
| CI & VCS | Git, GitHub, GitHub Actions |

---

## Android SDK Baseline

- `minSdk = 26` (Android 8.0)
- `compileSdk = 36` (Android 16)
- `targetSdk = 36` (Android 16)
- Application ID: `com.uplift.app`
- Exact alarm permission: `SCHEDULE_EXACT_ALARM` only. `USE_EXACT_ALARM` is **not** used without a separate Google Play policy eligibility review.

---

## Repository Structure

```text
Uplift/
├── app/                            # Single Android Gradle module (:app)
│   ├── src/main/java/com/uplift/app/
│   │   ├── core/                   # config, di, designsystem (network/security/permissions in later stages)
│   │   ├── data/                   # local/db (Room), datastore, repositories (later stages)
│   │   ├── navigation/             # Top-level destinations & NavHost
│   │   └── features/               # home, circles, tasks, activity, profile
│   └── src/test/                   # JVM unit tests
├── docs/                           # Product, architecture, UX, schema, and plan specs
├── gradle/                         # Version catalog (libs.versions.toml) & wrapper config
├── .github/workflows/              # Android CI workflow
├── README.md
└── .gitignore
```

`supabase/` (migrations, Edge Functions, seed data) will be introduced in Stage 3.

---

## Architectural & Security Principles

- **Local alarm authority:** Remote alarms are requested via Supabase and delivered via FCM, but scheduled and rung locally on the recipient's device via `AlarmManager` + `Room`. The backend never reports `scheduled` until the recipient device confirms local scheduling.
- **Consent before control:** Circle membership never grants remote alarm access or exposes private tasks. Sleep Shield protections apply server-side and locally.
- **Safe dismissal:** Stopping a ringing alarm never requires completing a maths challenge.
- **Circle-attributed leaderboards:** Circle leaderboards count Circle-attributed XP only (shared tasks, Circle challenges, and Circle-linked alarms). Personal tasks and personal wake-ups count toward personal XP only.
- **Zero client secrets:** Service-role keys, FCM service account credentials, signing keystores, and `google-services.json` must never be committed to Git or bundled in the APK.

---

## Local Development Prerequisites

1. **JDK 17** (or Android Studio's bundled JBR)
2. **Android Studio** (Meerkat 2024.3.1 Patch 1+ / Narwhal 2025.1.3+ recommended for AGP 8.13 & API 36)
3. **Android SDK Platform 36** and matching Build-Tools installed via SDK Manager
4. Optional for Stage 3+: untracked `local.properties` containing only public client configuration (`SUPABASE_URL`, `SUPABASE_PUBLISHABLE_KEY`)

### Current Status

- **Stage 0 (Workspace & Docs):** Complete.
- **Stage 1 (Android Project Skeleton):** Skeleton created; awaiting local JDK 17 / Android SDK 36 installation to run Gradle wrapper bootstrap, compilation, unit tests, and device launch verification.

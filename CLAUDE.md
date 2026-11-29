# CLAUDE.md – Net Swiss Knife

This file is the primary reference for Claude Code when working on this repository.
Read it in full before making any changes.

---

## Project Overview

**Net Swiss Knife** is a production-quality Android networking utilities app.
It provides a collection of networking diagnostic tools (Ping, DNS, Port Scanner, etc.)
in a clean, modern Jetpack Compose + Material 3 UI.

---

## Module Layout

```
android-network-tools/
├── app/                  # Android UI layer (Compose, ViewModels, Navigation, Hilt)
├── core-domain/          # Pure Kotlin – use cases, business logic
├── core-network/         # Pure Kotlin – network primitives, protocols, models
├── .github/
│   └── workflows/
│       ├── ci.yml               # Build & test on every push/PR to main
│       ├── release.yml          # Package & publish signed release APK/AAB
├── claude/
│   └── tool_instructions.md    # Step-by-step guide for adding new tools
├── CLAUDE.md                   # ← this file
└── README.md
```

### Layer Responsibilities

| Module | Language | Purpose |
|--------|----------|---------|
| `:core-network` | Pure Kotlin | Network interfaces, result wrappers, protocol implementations |
| `:core-domain` | Pure Kotlin | Use cases that orchestrate `:core-network` |
| `:app` | Kotlin + Android SDK | UI screens, ViewModels, navigation, DI wiring |

---

## Tech Stack

| Concern | Technology | Notes |
|---------|-----------|-------|
| Language | Kotlin 2.4.x | JDK 21, Kotlin DSL everywhere |
| UI | Jetpack Compose + Material 3 | **High-fidelity, animated UI required** |
| Navigation | Navigation Compose 2.10.x | Bottom nav + animated transitions |
| DI | Hilt 2.60.x | `@HiltViewModel`, `@AndroidEntryPoint` |
| Async | Coroutines + Flow | `viewModelScope`, `StateFlow` |
| Quality | Android Lint + CodeQL | Lint gates on errors (warnings reported, not blocking); dependency updates are reported from the root build |
| Testing | JUnit 5 + MockK | TDD (Red → Green → Refactor) |
| Build | AGP 9.x, Gradle 9.x Kotlin DSL + Version Catalog | `gradle/libs.versions.toml` |
| Min SDK | 26 (Android 8.0) | Target SDK 37 |

---

## UI Requirements – CRITICAL

**Every screen and every tool MUST use modern, high-fidelity UI.**
Placeholder "Coming soon" screens are acceptable during development but must still
follow the patterns below. Do not ship bare `Box { Text("Coming soon") }`.

### Required Patterns

1. **Animated screen entry** – All screens must use `LaunchedEffect` + `animateFloatAsState`
   (or `AnimatedVisibility`) to animate content in on first composition.
   ```kotlin
   var visible by remember { mutableStateOf(false) }
   LaunchedEffect(Unit) { visible = true }
   AnimatedVisibility(visible, enter = fadeIn() + slideInVertically()) { ... }
   ```

2. **Navigation transitions** – `AppNavHost` must define `enterTransition`, `exitTransition`,
   `popEnterTransition`, `popExitTransition` on every `composable { }` entry.
   Use `fadeIn + slideInVertically` / `fadeOut + slideOutVertically` as defaults.

3. **Card-based layouts** – Use `ElevatedCard` or `OutlinedCard` from Material 3 for
   result panels, info sections, and tool tiles. Never use raw `Column` as a top-level container.

4. **Loading states** – Show an animated `CircularProgressIndicator` (or custom pulsing
   animation) while network operations are in progress.

5. **Shimmer / skeleton placeholders** – For items that load asynchronously, show a
   shimmer animation while loading rather than empty space.

6. **Smooth transitions** – Use `Crossfade` or `AnimatedContent` when switching between
   UI states (loading → result → error).

7. **Ripple and haptic feedback** – All interactive elements must have visible ripple
   feedback. Use `Indication` defaults from Material 3.

8. **Gradient accents** – Use `Brush.linearGradient` / `Brush.radialGradient` for hero
   areas, icons, and decorative backgrounds.

9. **Typography scale** – Use the full Material 3 typography scale:
   `displaySmall` for screen titles, `titleMedium` for section headers,
   `bodyMedium` for content, `labelSmall` for metadata.

10. **Dark-mode-safe** – All colors must reference `MaterialTheme.colorScheme.*` tokens,
    never hardcoded hex values in composables.

### Minimum UI Checklist per Tool Screen

- [ ] Animated entrance (fade + slide)
- [ ] Input field with `OutlinedTextField`, icon, and clear button
- [ ] Animated loading indicator while the use case executes
- [ ] `ElevatedCard` for displaying results
- [ ] `AnimatedContent` or `Crossfade` between states (idle / loading / success / error)
- [ ] Error state with `MaterialTheme.colorScheme.error` styling and retry action
- [ ] All strings in `strings.xml` (no hardcoded strings in composables)

---

## Development Workflow

### Adding a New Tool

Follow `claude/tool_instructions.md` exactly. Summary:

1. Write failing tests (`./gradlew :core-network:test` → RED)
2. Implement `:core-network` repository + model
3. Add `:core-domain` use case + tests
4. Create ViewModel in `:app`
5. Build the Compose screen (**follow UI requirements above**)
6. Wire into `NavRoutes` + `AppNavHost` with animated transitions
7. Add Hilt module if needed
8. Refactor while keeping tests green
9. `./gradlew test && ./gradlew :app:assembleDebug` must both pass
10. **Update `README.md`** – add an entry in the Features section and update the Available Tools table (see README Sync policy below)

### README Sync Policy – MANDATORY

`README.md` is the source of truth for what the app can do. It **must** be kept in sync with the implementation at all times.

**When adding a tool:**
- Add a subsection under `## Features` describing the tool's capabilities, key parameters, and what it returns.
- Add a row to the `## Available Tools` table with status `Implemented`.

**When removing or significantly changing a tool:**
- Update or remove the corresponding `## Features` subsection.
- Update the `## Available Tools` table row accordingly.

**Never leave a tool as `Placeholder` in the table if a working implementation exists.**
The Features section must accurately reflect actual behaviour (parameters, record types, preset ranges, etc.) — not aspirational or planned behaviour.

### TDD Cycle

```
RED:     Write failing test → ./gradlew :core-network:test (fails)
GREEN:   Write minimal impl → ./gradlew :core-network:test (passes)
REFACTOR: Clean up → ./gradlew test (all pass)
```

---

## Build Commands

```bash
# Run all unit tests
./gradlew test

# Run tests for a single module
./gradlew :core-network:test
./gradlew :core-domain:test

# Build debug APK
./gradlew :app:assembleDebug

# Build release APK (requires signing config)
./gradlew :app:assembleRelease

# Build release AAB (for Play Store)
./gradlew :app:bundleRelease

# Check Kotlin formatting and static analysis
./gradlew ktlintCheck detekt --no-daemon --no-parallel

# Regenerate per-module lint baselines after reviewing the current findings
./gradlew ktlintGenerateBaseline detektBaseline --no-daemon --no-parallel

# Clean
./gradlew clean

# Coverage (Kover)
./gradlew :app:koverVerify        # enforce 90% on pure, non-Compose app logic
./gradlew :core-network:koverVerify :core-domain:koverVerify   # enforce 70% each
./gradlew :app:koverHtmlReport    # scoped :app report
./gradlew :core-network:koverHtmlReport :core-domain:koverHtmlReport
```

> Coverage floors are declared per module in each `build.gradle.kts`. The `:app`
> rule only covers the classes listed in its Kover `includes` block — pure,
> non-Compose logic — not the whole module. All three `koverVerify` tasks run in
> `ci.yml`, so lowering a floor to make a build pass is a change to a quality
> gate and belongs in its own commit with a stated reason.

> SonarCloud analyses the repository automatically and has no rule configuration in the
> repo. Fix a finding where it is real. Where it is not, suppress it at the declaration with
> `@Suppress("kotlin:Sxxxx")` and a one-line reason. Cognitive complexity (`kotlin:S3776`) is
> suppressed per function without a reason: detekt already gates complexity and its baseline
> tracks that debt, so do not add the suppression to new code to get past a finding.

> Run only one Gradle invocation at a time on memory-constrained hosts.
> `gradle.properties` pins `org.gradle.jvmargs=-Xmx1024m -XX:MaxMetaspaceSize=768m`, `kotlin.daemon.jvmargs=-Xmx768m`,
> `org.gradle.parallel=false`, and `org.gradle.workers.max=1` for exactly this reason.
> Concurrent builds share that heap and make test workers time out or get SIGKILLed
> in ways that look like real test failures. If a run dies with no output, stop the
> daemons (`./gradlew --stop`) before retrying rather than assuming a code problem.

---

## CI / CD Pipelines

| Workflow | Trigger | Purpose |
|----------|---------|---------|
| `ci.yml` | Push / PR to `main` | Run tests + build debug APK |
| `release.yml` | New `vYYYY.MM.DD.N` tag (N=1–99) or manual dispatch | Sign + publish release APK/AAB to GitHub Releases |

### Publishing (release.yml)

The release workflow uses GitHub Actions secrets for signing:

Release tags use `vYYYY.MM.DD.N`, with a daily suffix from 1 to 99. Manual dispatch allocates and reserves the next unused suffix for the current UTC date. The version code is `YYYYMMDD × 100 + N`; release tags are immutable.

| Secret | Description |
|--------|-------------|
| `RELEASE_KEYSTORE_BASE64` | Base64-encoded `.jks` / `.keystore` file |
| `RELEASE_KEYSTORE_PASSWORD` | Keystore password |
| `RELEASE_KEY_ALIAS` | Key alias |
| `RELEASE_KEY_PASSWORD` | Key password |

Set these in **GitHub → Settings → Secrets and variables → Actions** before running the workflow.

Signing is **mandatory** for a release run. The `Check signing configuration` step
reads all four secrets into env vars and fails the job listing any that are missing,
so a release can never be published unsigned or, worse, signed with the debug key.
The decoded keystore lives only at `$RUNNER_TEMP/release.keystore` and is removed by
a final `if: always()` step.

> **Important – GitHub Actions limitation:** The `secrets` context is **not** available
> inside `if:` expressions. Do **not** write `if: secrets.XYZ != ''` in this workflow —
> it will cause a parse error and the entire workflow will fail to load. Test secret
> presence inside a `run:` step via `env:` instead, as the signing check does.

---

## File Naming Conventions

| Entity | Convention | Example |
|--------|-----------|---------|
| Tool name | PascalCase | `WhoisLookup` |
| Route string | lowercase, no spaces | `whois` |
| Package suffix | lowercase, no underscores | `whois` |
| Compose screen file | `<ToolName>Screen.kt` | `WhoisScreen.kt` |
| ViewModel | `<ToolName>ViewModel.kt` | `WhoisViewModel.kt` |
| Repository interface | `<ToolName>Repository.kt` | `WhoisRepository.kt` |
| Use case | `<ToolName>UseCase.kt` | `WhoisUseCase.kt` |
| Hilt module | `<ToolName>Module.kt` | `WhoisModule.kt` |

---

## Architecture Invariants

- `:core-network` must **never** import Android SDK classes.
- `:core-domain` must **never** import Android SDK classes.
- `:app` may import from both `:core-network` and `:core-domain`.
- ViewModels must be annotated with `@HiltViewModel` and inject via `@Inject constructor`.
- All async operations must run in `viewModelScope` using coroutines.
- UI state must be exposed as `StateFlow<UiState>` from the ViewModel.
- Navigation routes must be declared in `NavRoutes.kt` only – never as raw strings.

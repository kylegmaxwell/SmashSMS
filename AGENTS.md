# Repository Guidelines for Agents

## Device & Test Safety
- **Do not run `connectedDebugAndroidTest` on a connected physical phone without explicit user confirmation.** Android Gradle Plugin's `connectedDebugAndroidTest` uninstalls `com.smashsms` after tests finish, wiping the Room database (`allowed_senders`, `quarantined_messages`, `custom_keywords`, `rule_stats`), runtime permissions, Notification Listener access, and Shizuku authorization. Prefer `app:testDebugUnitTest` or an emulator.
- **Never combine `connectedDebugAndroidTest` and `installDebug` in the same Gradle command.** If instrumentation tests are run on a test device/emulator, run `app:installDebug` as a separate command afterward.

## Privacy, Secrets & Git Hygiene
- **Never commit secrets or personal/device data.** Keep API keys, keystores, device serial numbers, ADB dumps, real contact names, business names, phone numbers, and real message text out of source code, tests, comments, docs, and git history.
- **Use synthetic placeholders in code and tests** (e.g., `"Corner Pharmacy"`, `"Department Store"`, `"Tax Service Alerts"`, and `555` phone numbers such as `+15550101234`).
- **Keep local tooling artifacts out of git.** Ensure IDE, Kotlin compiler cache, and local Gradle/device files (`.idea/`, `.kotlin/`, `.gradle/`, `local.properties`, `build/`) remain ignored in `.gitignore`.

## Workflow & Communication
- **Wait for explicit approval before editing code or running device/ADB commands** when planning, discussing, or troubleshooting—never start implementing until the user says to go ahead.
- **Keep responses short, direct, and easy to scan.** Avoid repeating plans or dumping long lists of questions.


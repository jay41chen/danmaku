# 0050 — Android: the build enforces the architecture rules, with modules and visibility first and custom lint for the rest

**Status**: Accepted (2026-12-28).

## Context

A review of the Android code found no violated dependency, but several rules existed only in ADRs and in the author's
head:

- Screens lived in `:app`, which has to depend on `:data` because Hilt needs to see the implementations. A screen could
  therefore import anything public in `:data`, including the classes that mirror the server's JSON.
- Use cases had a method called `run`, the same name as Kotlin's scope function. `loginUseCase.run { ... }` compiles and
  never logs in ([ADR 0038](0038-android-naming-conventions.md)).
- One new public method on a ViewModel would bring back two ways of sending user input.

## Decision

Each rule is enforced by the strictest tool that can express it:

| Tool | Rule |
|---|---|
| Gradle modules | `:ui` (screens, ViewModels, resources) depends on `:domain` only. `:domain` depends on neither. `:app` is start-up and wiring: it sees all three |
| Kotlin visibility | Repositories, API interfaces and JSON classes in `:data` are `internal` |
| Custom Android Lint rules (`:lint`) | What neither can express: see below |

| Lint rule | Reports |
|---|---|
| `UseCaseExecute` | A use case whose only public method is not a single `execute` |
| `UseCaseScopeFunction` | Kotlin's `run { }` called on a use case |
| `ViewModelSingleEntry` | A public method other than `onIntent` on a ViewModel. A read-only query needs `@Suppress` with a reason; `RoomViewModel.nowMillis` is the only one |
| `SerializableVisibility` | A `@Serializable` class in `:data` that is not `internal` or `private`, so the visibility rule above cannot be forgotten |

All four are errors. `./gradlew lint` checks every module; the pre-push hook (when `android/` changed) and CI run it.
`lintDebug` skips `:domain`.

Android Studio reads `lintChecks` only from Android modules, so it never loads the rules for `:domain`, which is plain
Kotlin. `android/lint.xml` therefore also names the rule jar (`lintJars`), a setting that is not limited to Android
modules. `lintChecks` stays, because it is what makes Gradle build the jar first.

`:ui` was split now rather than later, because the cost of moving grows with every new screen.

## Alternatives considered

- **Keep screens in `:app` and forbid the import with lint.** Works, but a compiler error cannot be suppressed and needs
  no code of ours.
- **One module per feature.** Six screens share the theme, navigation and strings; one module already gives the boundary.
- **detekt.** Naming and import rules need only configuration, but the stable version (1.23.8) is built on Kotlin 2.0
  while this project uses 2.3, and version 2 is still an alpha. It could not express the ViewModel rule without custom
  code either.
- **A text search in a script.** Matches comments, and cannot tell a use case's `run` from another type's.
- **Running lint in pre-commit.** About 16 s after changing one file; too slow for every commit, so it runs in pre-push: about 5 s
  when nothing changed, about a minute after a large change.

## Consequences

- A new screen goes into `:ui`; anything it needs from `:data` has to go through a use case in `:domain`.
- The lint library version has to follow the Android Gradle Plugin (AGP 9.3.1 → lint 32.3.1). The lint API is not final, so
  an AGP upgrade may require changes in `:lint`.
- Lint can be switched off with `@Suppress`, and the pre-push hook with `--no-verify`; CI is the last check.
- Studio shows no custom rules until the jar exists: run `./gradlew :lint:jar` after a fresh clone or a `clean`. Without
  the jar, lint only prints a warning.
- Known gaps: public lambda properties, public `var`s and top-level extension functions are not seen as entry points, and
  `with(useCase) { }` is not reported. Test code is not checked.
- A use case has to declare `execute` itself: one inherited from a base class is reported as missing.

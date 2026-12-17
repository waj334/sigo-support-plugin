<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# SiGo Plugin Changelog

## [Unreleased]

### Added

- SDK setup: stage the SiGo SDK with `sigoc root` and set it as the project's GOROOT; restage it when stale.
- Detection of SiGo projects, with a "Configure SiGo" notification.
- SiGo target switcher in the status bar; the active target sets the Go plugin's build tags, OS and Arch.
- Completion, quick documentation and inspections for `//sigo:` directives.
- No "missing function body" error on `//sigo:extern` / `//sigo:linkage` functions.
- JSON Schema for `target.yaml`.
- *Build SiGo Target* with progress and diagnostics in the Build tool window, and optional diagnostics after saving.
- Settings: `sigoc` path, automatic configuration, diagnostics after saving, serial console defaults.
- SiGo Flash, Build and Test run configurations, created from `func main`, `target.yaml` and test functions.
- Tests run in QEMU or on the board and show in the test runner.
- A toolbar device picker.
- The SiGo Console tool window, which reconnects after flashing.
- A warning when `sigoc doctor` reports failed checks.
- Debugging through `sigoc dap`: SiGo Debug configurations (launch or attach), Debug for SiGo Flash configurations, Go line breakpoints, function, assembly line, panic and hard fault breakpoints, goroutines as threads, variables, watches and set value.

<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# SiGo Plugin Changelog

## [Unreleased]

### Added

- SDK setup: stage the SiGo SDK with `sigoc root` and set it as the project's GOROOT; restage it when stale.
- Detection of SiGo projects, with a "Configure SiGo" notification.
- A SiGo New Project template: pick a target CPU (from `sigoc targets`), a programmer and a module path, and get a `target.yaml`, a `main.go` that imports the CPU's platform package, and a `go.mod` requiring `pkg.si-go.dev/chip`; the project opens configured.
- Board templates in the New Project wizard: pick a board (from `sigoc boards`) and its CPU and programmer are chosen, `main.go` blinks its LED through the board package, and `go.mod` requires `pkg.si-go.dev/board`. New projects get a debug configuration for the status bar's target.
- The New Project wizard sets up multi-core chips as SMP, single-core or AMP (the STM32H747's Cortex-M7 and -M4; the RP2350's two cores, each Arm or RISC-V), and starts the board's USB serial port for println and the GDB stub (on by default). Go support is enabled in new projects and in modules added to a SiGo project.
- The Goroutines tab shows heap use as a bar.
- SiGo target switcher in the status bar; the active target sets the Go plugin's build tags, OS and Arch.
- Completion, quick documentation and inspections for `//sigo:` directives.
- No "missing function body" error on forward declarations (`//sigo:extern` / `//sigo:linkage` / `//sigo:linkname`, `.S`-backed packages, and SiGo bare-metal packages).
- JSON Schema for `target.yaml`.
- *Build SiGo Target* with progress and diagnostics in the Build tool window, and optional diagnostics after saving.
- Settings: `sigoc` path, automatic configuration, diagnostics after saving, serial console defaults.
- SiGo Flash, Build and Test run configurations, created from `func main`, `target.yaml` and test functions.
- Tests run in QEMU or on the board and show in the test runner.
- A toolbar device picker.
- The SiGo Console tool window, which reconnects after flashing.
- A warning when `sigoc doctor` reports failed checks.
- Debugging through `sigoc dap`: SiGo Debug configurations (launch or attach), Debug for SiGo Flash configurations, Go line breakpoints, function, assembly line, panic and hard fault breakpoints, goroutines as threads, variables, watches and set value.
- Toolchain version manager in Settings: install, switch, and uninstall GitHub release and nightly SiGo toolchains (with SHA-256 verification) alongside local installations, with automatic update notifications for stable releases and manual or optional automatic background updates for nightly builds.
- Automatic editor-focus switching between host Go and SiGo GOROOT/build tags (including nearest `target.yaml`, multi-core matching, and package-path target inference for `chip`, `board`, `runtime`, and `.S`/`.s` files without a `target.yaml`) for mixed workspaces, with a status bar `SDK: Auto | Go | SiGo` override and configured CPU indicator when SiGo is active.
- New Project wizard pins compatible `pkg.si-go.dev/chip`, `board`, and `drivers` module versions reported by `sigoc ide version`.
- Standalone GNU/LLVM assembly support (`.S` and GNU-syntax `.s` files in SiGo packages) for ARM, RISC-V, and Xtensa with syntax highlighting, inactive `#ifdef`/`#ifndef`/`#if` branch dimming based on the active target CPU, color settings, commenting, brace matching, context-aware completion (Go package symbols via `runtime.<caret>`, `.equ`/`#define` constants, `#ifdef`/`#if defined(...)` macros from compiler built-ins, `//sigo:define`, and `target.yaml` `linkerDefines`, `.L*` local/global labels, directives, and architecture-aware instructions/registers), Ctrl+Hover hyperlink underline & signature/define tooltips, hover/Quick Documentation, Go-to-Declaration, and Find Usages across assembly labels/constants/defines, `//sigo:export`/`//go:export`/`//sigo:extern`/`//sigo:define` directives, `target.yaml` `linkerDefines`, and Go functions/variables, without requiring CLion.
- Inline assembly (`asm.Inline` / `asm.InlineWithResult`) language injection, `{{alias}}` completion & Go-to-Declaration, and inspections for empty templates, undefined/duplicate/unused aliases, and out-of-range `$N` constraint indices.

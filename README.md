# SiGo plugin for JetBrains IDEs

Support for [SiGo](https://si-go.dev), the Go compiler for bare-metal
microcontrollers, in GoLand and in IntelliJ IDEA Ultimate with the Go plugin.

<!-- Plugin description -->
- **SDK:** stages the SiGo SDK with `sigoc root`, sets it as the project's
  GOROOT, and restages it when SiGo or the host Go changes.
- **Target:** a status-bar switcher picks the active SiGo target: a
  `target.yaml` (and a core of a multi-core one) or a bare CPU. Its build tags,
  OS and Arch become the Go plugin's build target, so code insight sees the
  files a `sigoc` build compiles.
- **Directives:** completion, quick documentation and inspections for
  `//sigo:` directives; body-less `//sigo:extern` / `//sigo:linkage` functions
  aren't flagged as missing a body.
- **`target.yaml`:** a JSON Schema with completion and validation.
- **Builds:** *Build | Build SiGo Target* runs `sigoc build --json` and shows
  its progress and diagnostics in the Build tool window. With
  *Show sigoc diagnostics after saving* on, saved `.go` files trigger a build
  whose errors are marked in the editor.
- **Run configurations:** *SiGo Flash*, *SiGo Build* and *SiGo Test*, created
  from `func main`, a `target.yaml` (gutter icon on `cpu:` / `cores:`) or a
  test function. Multi-core targets build one core or all of them into one
  image. Tests run in QEMU, or on the board, in the IDE's test runner.
- **Devices:** a toolbar picker lists attached boards, probes and serial ports
  and chooses the one SiGo Flash and Test program. When several devices match,
  a notification offers each one.
- **Serial console:** the *SiGo Console* tool window monitors serial ports, one
  tab each. It pauses while a board is flashed over USB and reconnects when the
  board comes back, even under a new port name.
- **Debugging:** *SiGo Debug* configurations, and the Debug button of SiGo
  Flash ones, debug the firmware through `sigoc dap`: program (or attach),
  then break on Go line, function and assembly line breakpoints, and on runtime
  panics and hard faults. Goroutines show as threads, and a step stays on its
  goroutine. Frames, variables, watches, set value and GDB expressions work as
  in any debugger.
<!-- Plugin description end -->

## Requirements

- GoLand 2025.1 or later, or IntelliJ IDEA Ultimate 2025.1 or later with the Go
  plugin.
- `sigoc` with IDE interface 1 or later (`sigoc ide version`). The plugin finds
  it from *Settings | Languages & Frameworks | SiGo*, then `PATH`, then
  `$SIGOROOT/bin`.
- For debugging: GDB 14 or later built with Python (`gdb-multiarch`, or the
  toolchain's GDB for the target).

## How it works

`sigoc` owns all SiGo knowledge; the plugin runs its IDE commands and reads
their JSON:

| Command | Used for |
| :--- | :--- |
| `sigoc ide version` | interface version check |
| `sigoc ide info [target.yaml] [--core N] [--cpu C --float F]` | SDK path and status, active tags, GOOS/GOARCH, cores |
| `sigoc root --if-stale --json -o <sdk>` | staging the SDK |
| `sigoc ide directives` | directive completion, docs and inspections (a copy is bundled for when `sigoc` is missing) |
| `sigoc schema target` | the `target.yaml` schema (a copy is bundled) |
| `sigoc targets --json` | the "Other CPU…" list |
| `sigoc build --json` / `flash --json` | builds, flashing and diagnostics |
| `sigoc test --json` | tests, as `testPackage` and `test` events |
| `sigoc devices --json` | the device picker |
| `sigoc monitor` | the serial console (bytes on stdin/stdout, status on stderr) |
| `sigoc doctor --json` | a warning when the installation is broken |
| `sigoc dap` | debugging: a Debug Adapter Protocol server on stdin/stdout |

The Go plugin settings it writes are the project's GOROOT (`GoSdkService`,
stored in `.idea/workspace.xml`) and each module's build target
(`GoModuleSettings`: custom tags, OS and Arch, stored in the `.iml`). OS and
Arch have to match `sigoc`'s (`linux` and the target's GOARCH, such as `arm`),
because the Go plugin matches GOARCH file-name suffixes like `_arm.go` against
Arch only, not against the custom tags.

## Development

```sh
./gradlew buildPlugin test     # build against GoLand 2025.1 and run the tests
./gradlew verifyPlugin         # check compatibility with GoLand 2025.1 and the latest
./gradlew runIde               # run in GoLand 2025.1
./gradlew runGoLand            # run in the latest GoLand
./gradlew runIdea              # run in the latest IntelliJ IDEA with the Go plugin
```

The `sigoc` integration tests run when `SIGOC` names a `sigoc` binary and
`SIGO_EXAMPLE` a SiGo project directory with a `target.yaml` (the debugger test
also needs it to target QEMU, `qemu-system-arm` and GDB):

```sh
SIGOC=$SIGOROOT/bin/sigoc SIGO_EXAMPLE=$SIGOROOT/examples/qemu/mps2an500/goroutines ./gradlew test
```

The plugin compiles against the oldest supported release (`sinceBuild = 251`).
The Build tool window events it uses (`com.intellij.build.events.impl`) are
deprecated in 2026.3, and their replacement (`BuildEvents`) doesn't exist in
2025.1; switch when `sinceBuild` moves past it. Likewise `XDebuggerManager.startSession` and
`XDebugSession.getRunContentDescriptor`, which the debug runner uses.

The debugger speaks DAP with its own small client (`debug/DapClient.kt`, on the
platform's Gson) rather than bundling lsp4j.debug. Line breakpoints in `.go`
files are the Go plugin's own type (`DlvLineBreakpoint`), so the breakpoints a
user sets in GoLand work in SiGo sessions as they are.

# Changelog

All notable AutoStopper changes are documented here.

## [Unreleased]

## [3.0.2] - 2026-12-23

### Changed

- The installation guide and the examples now limit the `autostopper-docker` socket proxy to the
  containers AutoStopper manages, so a compromised proxy cannot stop other containers on the host or
  read their environment variables. Existing deployments keep working unchanged. To adopt this, put
  your container names in `-allowGET` and `-allowPOST`, and update both when you add a server (#198).
- AutoStopper now handles connection attempts after other plugins (`PostOrder.LAST`), so it sees their
  final decision and target server (#198).
- `connect_timeout_millis` now also covers looking up the backend's host name (#198).

### Fixed

- A backend that answered the Minecraft status probe one byte at a time could hold an AutoStopper worker
  far past `read_timeout_millis` and `timeout_seconds`. Two such backends stopped AutoStopper from
  starting or stopping any server. The read timeout now covers the whole response (#198).
- On an offline-mode proxy, a refused duplicate login under a waiting player's name cancelled that
  player's wake-up and left them connected with no server and no message (#198).
- A player whom another plugin denied in a later `ServerPreConnectEvent` handler could still start the
  server's container (#198).
- With Velocity's `kick-existing-players`, a player who reconnected while their earlier session was
  waiting for a server could be left connected with no server (#198).
- A `server_name` that differed from Velocity's name only in upper and lower case loaded and reported
  healthy, but joining that server never woke it. AutoStopper now uses Velocity's spelling and logs a
  warning (#198).
- Backend disconnect reasons and Docker errors in the proxy log no longer keep Unicode control
  characters (#198).
- Slow container stops no longer delay other servers' wake-ups. Manual stops, restarts and the
  inactivity check now use their own workers, so players can wake a server while others are still
  shutting down (#198).

## [3.0.1] - 2026-12-22

### Changed

- Velocity 4.3.1 (build 45) and 4.4.1 (build 1) are now tested stable runtimes. 4.4.1 replaces 4.2.0
  as the recommended line and the stable example, because PaperMC no longer supports Velocity 4.0
  through 4.3. The preview line now validates 4.4.2-SNAPSHOT (build 2) (#195).
- The supported Minecraft range now ends at 26.4.1 instead of 26.2, matching Velocity 4.4.1. Minecraft
  support follows the Velocity version you run, so 26.4.1 needs Velocity 4.4.1 (#195).
- The canonical build now uses the checksummed Maven 3.10.2 Wrapper (#191).
- When the backend refuses a player in the connection made right after startup, AutoStopper retries
  that player once after one second instead of failing straight away (#192).
- The proxy log warning for an unsuccessful backend connection now includes the disconnect
  reason Velocity received (#192).

### Fixed

- A player who joined the proxy straight into a monitored server and whose connection then failed
  was left connected with no server and no message. AutoStopper now disconnects them with the
  failure message (#192).

## [3.0.0] - 2026-11-20

### Changed

- With `endpoint: auto`, an `ssh://`, `npipe://` or TLS `DOCKER_HOST`, a selected Docker context, or
  a Windows host without `DOCKER_HOST` no longer falls back to the Docker CLI. AutoStopper now
  contacts no daemon in these cases. Every Docker operation reports `DAEMON_UNAVAILABLE`, and the
  proxy log names the cause and the fix. `docker.backend: api` no longer ignores such a
  `DOCKER_HOST` in favour of the sidecar or the local socket (#146).
- Waking a server sends one Docker inspect instead of two: the start request no longer re-checks the
  container first (#146).

### Removed

- The public `AutoStopperPlugin.getServer()`, `getLogger()` and `getServerManager()` methods. AutoStopper
  never used them, and they were not a supported integration point (#162).
- The Docker CLI backend, deprecated since 2.3.0. `docker.backend: cli` is now a configuration
  error, `auto` and `api` are accepted but have no effect, and the generated `config.yml` no longer
  contains the key. The `CLI_MISSING` Docker diagnostic is gone. The
  [2.3.x to 3.0.0 migration guide](docs/migration-2.3-to-3.0.0.md) covers moving off the CLI
  backend and the custom entrypoint pattern (#146).
- The `NO_MAPPING` telemetry outcome, its troubleshooting entry, and the "has no container mapping"
  player message. No code path produced them: a reload that removes a mapping during a startup
  ends it as `MAPPING_CHANGED`, as before (#162).
- The `STATUS_POLL` telemetry origin. Status checks and preflight never start a lifecycle operation,
  so no lifecycle log line carried it (#162).

## [2.3.2] - 2026-11-19

### Changed

- The plugin's Velocity descriptor now comes only from `velocity-plugin.json`, versioned from the
  build, so every JDK produces the same JAR. Velocity's plugin list now shows AutoStopper's
  description, which the previous JARs left out (#162).

### Removed

- AutoStopper no longer keeps in-memory lifecycle counters and duration statistics. Nothing displayed
  them, yet every lifecycle operation and stage updated them. The structured lifecycle log lines
  and the recent operations in `/autostopper status <server>` are unchanged; the configuration
  documentation now describes only the telemetry that is actually kept (#162).

## [2.3.1] - 2026-11-19

### Changed

- The README and the Modrinth page start with a self-contained quick start: the complete
  `docker-compose.yml` (socket proxy, Velocity with the Modrinth install, one managed server), the
  exact `velocity.toml` and `config.yml` edits, and the log lines that confirm it works. Each
  example's README now has its own step-by-step run instructions instead of pointing back to the
  README (#157).

### Fixed

- `/autostopper status` and the startup and reload preflight no longer fail with "Could not collect
  server statuses" or a `SaturationException` on networks with about 35 or more monitored servers.
  Container checks now run at most one per worker at a time instead of all at once, so a large
  network no longer fills the worker queue, and player wake-ups that arrive during a status check or
  preflight are no longer rejected as saturated (#163).

## [2.3.0] - 2026-10-22

### Added

- AutoStopper talks to the Docker Engine API directly over the Unix socket or plain TCP, so the
  proxy no longer needs the Docker CLI. The new `docker.backend` (`auto`, `api`, `cli`) and
  `docker.endpoint` (`auto`, `unix://…`, `tcp://…`) settings are validated on load and reload.
  `backend: auto` uses the API, finding the daemon through `DOCKER_HOST`, then an
  `autostopper-docker` socket-proxy sidecar, then `/var/run/docker.sock`. It falls back to the CLI
  for `ssh://` or TLS `DOCKER_HOST`, a selected Docker context, or Windows. The selected backend
  and endpoint are logged and shown at the end of `/autostopper status`. Existing deployments that
  mount the Docker socket keep working unchanged (#143).

### Changed

- The examples give Velocity Docker access through an `autostopper-docker` socket proxy
  (`wollomatic/socket-proxy`, pinned by digest) on an internal network. The proxy allows only
  container inspect, start, and stop, and only from the `velocity` service. Velocity runs the stock
  `itzg/mc-proxy` image with no custom entrypoint, no socket mount, and no host-specific values.
  The README, security, troubleshooting, and configuration docs describe this setup, and a new
  [2.2.0 to 2.3.0 migration guide](docs/migration-2.2.0-to-2.3.0.md) covers moving an existing
  deployment. The custom `docker-entrypoint.sh` pattern and the Docker CLI backend
  (`docker.backend: cli`) are deprecated and planned for removal in 3.0.0. Mounting the socket
  directly remains supported (#144).
- The examples and README install AutoStopper from Modrinth at startup through the proxy image's
  `MODRINTH_PROJECTS`, pinned to one release, with `MINECRAFT_VERSION` set as the image requires.
  There is no JAR to download; upgrading means changing the pin. The proxy contacts Modrinth on
  every start. Installing the JAR manually remains documented as the alternative; use one method
  only (#142).

### Removed

- `docker-entrypoint.sh` from the examples. Existing deployments that use it keep working (#144).

## [2.2.0] - 2026-10-18

### Added

- Failed `/autostopper start`, `stop`, and `restart` commands now state the cause in chat. In game,
  hovering shows the remediation and the typed outcome code (matching `outcome=` in `velocity.log`),
  clicking opens the matching troubleshooting section, and a suggested next command (the retry or
  `/autostopper status`) follows the line. Console senders get the same cause, remediation, outcome,
  and link as plain text. Player connection messages are unchanged (#124).
- `/autostopper help` for operators, and `/autostopper status` when any server has failed, end with
  `Troubleshooting · Get help` links. Documentation links are pinned to the running release (#124).
- `docs/troubleshooting.md` documents every manual command failure outcome (#124).
- `docs/troubleshooting.md` has an outcome reference covering every `outcome=` code in lifecycle
  log lines, including player connection outcomes, `NO_MAPPING`, `PROXY_SHUTDOWN`, and success
  codes (#123).
- `/autostopper status <server>` shows one server in detail: state and, while waking, the startup
  stage, hold, waiting players, time since activity, and the last failure with its age, cause, and
  fix. The console prints the exact failure time; players hover the age for it. It inspects only
  that server's container and tab-completes mapped server names. In game, clicking a server name in
  `/autostopper status` opens its detail view (#125).
- `/autostopper status <server>` lists the server's last 10 completed lifecycle operations, newest
  first: startups, manual starts, stops, and restarts, and automatic stops, each with its age, who
  started it, its typed outcome (matching `outcome=` in `velocity.log`), and its duration. The
  history is in memory only; a proxy restart clears it, and a reload clears it for servers whose
  mapping was removed, added, or changed (#129).

### Changed

- `/autostopper status` shows the last failure's age (`last failure 3m ago during …`) instead of a
  raw ISO-8601 timestamp, and leaves the remediation to `/autostopper status <server>`. Activity and
  failure ages share one format, and ages of a day or more read `2d 3h ago` (#125).
- Velocity 4.1.0 (build 22) and 4.2.0 (build 30) are now tested stable runtimes alongside 4.0.0, with 4.2.0 the recommended production line and the stable example. The preview line now validates Velocity 4.2.1-SNAPSHOT (build 41). The packaged-runtime CI matrix, smoke profiles (`stable-4.0`, `stable-4.1`, `stable`, `preview`), release-candidate E2E, and release metadata were updated to match. Pull requests run only `legacy`, `stable`, and `preview`; the release gate also runs `stable-4.0` and `stable-4.1` (#134).
- `/autostopper` now shows clickable Docs, GitHub, Modrinth, and Changelog links to everyone, and
  the version opens the release notes; console senders get the URLs as plain text. Documentation
  and changelog links are pinned to the running release (#131).
- `/autostopper help` groups commands under General, Lifecycle, and Holds, uses consistent
  imperative descriptions (also used by usage messages), drops the `/autostopper` and
  `/autostopper help` entries, and shows each command's permission on hover. Sources without
  operator commands get the project links instead of an empty list (#131).
- A cancelled manual stop now reports `Stopping server <name> was cancelled.` instead of the start
  wording (#124).
- Readiness checks no longer hold an AutoStopper worker for the whole readiness window. Each
  attempt runs as a short, individually bounded task, and the probe interval between attempts waits
  on a timer instead of a sleeping worker. Concurrent startups no longer delay other servers' status
  checks, startups, stops, the inactivity scan, or `/autostopper status`. Readiness deadlines,
  probe intervals, outcomes, cancellation, and shutdown are unchanged. If AutoStopper is saturated
  before the first attempt, the startup still reports `OVERLOADED`; a later attempt skipped for
  saturation is retried at the next interval within the same deadline (#95).
- The canonical build is the checksummed Maven 3.10.0 Wrapper. Maven's auto-discovered repository
  prefix filter is disabled in `.mvn/maven.config` because the PaperMC repository can publish a
  prefix file that omits `com.velocitypowered`, which blocks Velocity API resolution.

### Fixed

- A startup opened by `/autostopper start` or `/autostopper restart` now logs
  `origin=MANUAL_COMMAND` in its `op=STARTUP` lifecycle line instead of `origin=PLAYER_CONNECTION`
  (#129).
- A startup whose next step throws unexpectedly now fails with the stage's error outcome, so the
  server becomes `FAILED` instead of staying in `STARTING` until the proxy restarts. A manual
  restart in that case reports `START_FAILED` instead of never completing (#118).
- A manual stop that loses its server to another operation now ends `CANCELLED` and leaves that
  operation's state alone, instead of stopping the container or returning the server to `READY` (#119).

## [2.1.1] - 2026-09-26

### Fixed

- Servers whose container stops outside AutoStopper (backend crash, in-game `/stop`, manual
  `docker stop`) no longer stay `READY` after a prior successful connection. The inactivity scan and
  refused connection attempts now reconcile the stopped container through the revision-guarded
  lifecycle path, so the next player connection wakes the server again (#93).
- Stops now honor the container's own stop grace period (`StopTimeout`, Compose
  `stop_grace_period`) instead of cutting `docker stop` off at a fixed 10-second deadline. The
  deadline is the grace period plus the Docker command timeout, with Docker's 10-second default when
  unset and a 10-minute cap. A stop whose CLI still times out is re-inspected and reported as
  stopped when the container has already exited. The stop command remains `docker stop <container>`
  (#94).
- The examples give managed backends `stop_grace_period: 60s` so large worlds can finish saving.

## [2.1.0] - 2026-08-16

### Added

- Added coordinator-owned operator lifecycle commands for mapped servers: `/autostopper start <server>`,
  `/autostopper stop <server>`, `/autostopper restart <server>`, `/autostopper hold <server>`, and
  `/autostopper release <server>`.
- Added command-specific permission nodes (`autostopper.command.start`, `autostopper.command.stop`,
  `autostopper.command.restart`, `autostopper.command.hold`, `autostopper.command.release`) while
  retaining `autostopper.admin` as an explicit umbrella.
- Implemented runtime shutdown holds that suppress automatic inactivity shutdown without blocking
  manual commands or player-driven wake-up. Holds survive unchanged reloads and clear on proxy
  restart, mapping removal, or mapping replacement.
- Manual stop and restart enforce strict safety invariants, refusing execution if connected players
  or lifecycle waiters are present, with an immediate deterministic pre-Docker safety re-check on the
  worker thread.
- Manual restart runs as one atomic coordinator-owned stop → start → readiness sequence under a single
  authoritative future.
- Surfaced hold state in `/autostopper status` and updated `/autostopper help` with permission-filtered
  entries and argument tab completion.
- Pinned stable Velocity 4.0.0 build 6 as the production support line on Java 25, tested by the
  packaged-runtime system tests and the release-candidate Docker/Minecraft gate. Velocity 3.5.1 on
  Java 21 remains the tested minimum/floor, and Velocity 4.1.0-SNAPSHOT on Java 25 remains clearly
  labelled preview validation.
- Added the `RUNNING_UNVERIFIED` operational state so a Docker-running container is not reported as
  ready until AutoStopper has completed the configured readiness contract for the current mapping
  lifecycle.
- Connecting players now receive authoritative inspection, startup, readiness, connection, and
  terminal lifecycle messages. Late arrivals see the current shared stage and unique waiter count.
- Redesigned command and chat presentation around the brand identity ("Empty servers sleep. Players wake them."). Replaced legacy bracketed prefixes with clean brand prompts (`AutoStopper ›`, `AutoStopper ✓`, `AutoStopper !`), added scannable deterministic status rows with humanized states and durations, and introduced permission-filtered help with fuzzy command matching.
- Added contributor-facing message style guide (`docs/message-style-guide.md`).
- Added structured, typed lifecycle telemetry and bounded process-lifetime observability (#74). Authoritative
  lifecycle operations emit machine-parsable `INFO` log lines (`op=`, `server=`, `origin=`, `outcome=`,
  `elapsed_ms=`, `waiters=`) with monotonic duration measurement, and intermediate stage durations emit
  `DEBUG` logs. Simultaneous waiters receive 1 shared startup record plus individual connection wait records.
  Aggregates use thread-safe bounded memory with strictly zero PII and observational exception insulation.

### Changed

- Operational status now reconciles Docker observations lazily with mapping-aware lifecycle
  revisions. Active transitions remain authoritative, stopped/degraded Docker state overrides
  stale quiescent state, and results captured before reload, mapping replacement, or newer
  lifecycle work are discarded without eager startup readiness probing.

### Fixed

- Restored command and lifecycle messages on Velocity 3.5.1 by avoiding the Adventure 5
  component-builder ABI incompatibility and validating every message factory against the pinned
  Velocity runtimes.

## [2.0.0] - 2026-08-13

### Added

- Tested support lines for Velocity 3.5.1 build 615 on Java 21 and Velocity 4.1.0-SNAPSHOT build 16
  on Java 25, using one Java 21 bytecode plugin JAR.
- Explicit, isolated `server_name` to `container_name` mappings with startup/reload preflight.
- Real readiness strategies: Minecraft status protocol, Docker health, or either signal, all with
  bounded per-server deadlines.
- Shared lifecycle coordination so simultaneous players use one startup/readiness operation and
  stop/start/reload races have legal, deterministic outcomes.
- Bounded off-thread Docker execution, bounded plugin shutdown, cancellation, and saturated-worker
  handling without blocking Velocity event or command workers.
- Capped exponential retry for failed automatic stops while preserving activity until a confirmed
  stop.
- Atomic configuration reload: an invalid candidate is rejected completely and the previous
  immutable snapshot remains active.
- Permission nodes `autostopper.command.status` and `autostopper.command.reload`, plus the explicit
  `autostopper.admin` umbrella.
- Typed operational state and sanitized `/autostopper status` diagnostics with operator actions;
  raw Docker stderr remains in operator logs.
- Pinned legacy/current Compose examples, packaged Velocity runtime tests, a real
  Docker/Compose/Minecraft release-candidate gate, reproducible Maven Wrapper builds, strict
  dependency/package checks, SpotBugs, JaCoCo, and deterministic CI gates.
- Installation, security, configuration, troubleshooting, Modrinth, and 1.1.2 migration
  documentation.

### Changed

- Generated inactivity timeout and public documentation now agree on `300` seconds.
- New installations generate no monitored mappings instead of controlling example containers by
  default.
- Velocity's actual lowercase data path is documented as `plugins/autostopper/config.yml`.
- A running Docker container must pass configured readiness before waiting players are connected.
- Inactivity scans retain activity on Docker failures and stop only explicitly mapped, running,
  player-free servers.
- Managed containers are expected to exist in advance and use `restart: "no"`; unmonitored hubs
  remain outside AutoStopper's lifecycle.
- Docker socket/group access is explicitly documented as a privileged, host-root-equivalent trust
  boundary rather than ordinary non-root isolation.
- The canonical build is the checksummed Maven 3.9.16 Wrapper on JDK 21 through 25.

### Removed

- The prototype's custom `/server` command/interceptor. Velocity owns `/server` and its permissions;
  AutoStopper now observes normal pre-connect events.
- Unbounded fixed-delay startup behavior, blocking Docker work on platform workers, and partial or
  silent configuration fallback.

### Migration

Read the complete [1.1.2 to 2.0.0 migration guide](docs/migration-1.1.2-to-2.0.0.md) before replacing
the artifact. The runtime matrix, lowercase data path, permissions, readiness policy, explicit
mappings, pinned examples, and Docker security boundary all require operator review.

## [1.1.2]

- Last 1.x migration source and prototype release tag.

[3.0.2]: https://github.com/Criseda/AutoStopper/compare/3.0.1...3.0.2
[3.0.1]: https://github.com/Criseda/AutoStopper/compare/3.0.0...3.0.1
[3.0.0]: https://github.com/Criseda/AutoStopper/compare/2.3.2...3.0.0
[2.3.2]: https://github.com/Criseda/AutoStopper/compare/2.3.1...2.3.2
[2.3.1]: https://github.com/Criseda/AutoStopper/compare/2.3.0...2.3.1
[2.3.0]: https://github.com/Criseda/AutoStopper/compare/2.2.0...2.3.0
[2.2.0]: https://github.com/Criseda/AutoStopper/compare/2.1.1...2.2.0
[2.1.1]: https://github.com/Criseda/AutoStopper/compare/2.1.0...2.1.1
[2.1.0]: https://github.com/Criseda/AutoStopper/compare/2.0.0...2.1.0
[2.0.0]: https://github.com/Criseda/AutoStopper/compare/1.1.2...2.0.0
[1.1.2]: https://github.com/Criseda/AutoStopper/releases/tag/1.1.2

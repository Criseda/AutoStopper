# Release-candidate Docker/Minecraft E2E

This opt-in gate runs the exact packaged AutoStopper JAR through the pinned
stable Velocity 4.4.1 line in the Compose topology, a real Purpur 1.21.4
backend, and pinned headless Minecraft protocol clients. It covers first and
simultaneous joins, readiness, idle stop, restart, never-ready behavior, and
failed-stop retry.

## Topology

The scenarios (`happy-path`, `never-ready`, `failed-stop`) use the
socket-proxy topology from the examples. Velocity runs the stock
`itzg/mc-proxy` image with no entrypoint and no socket mount, has no `docker`
configuration, and finds Docker through `endpoint: auto`:

```text
velocity --tcp--> autostopper-docker --unix--> docker-api-fault-proxy --unix--> /var/run/docker.sock
         (internal network)          (shared volume)             (test only)
```

- `autostopper-docker` is the socket proxy from the examples: same pinned
  image, same `-allowfrom=velocity`, and an allowlist pinned to the managed
  container in the same way. The harness fails if the
  examples pin a different image. Its only difference is `-socketpath`, which
  points at the relay instead of the host socket.
- `docker-api-fault-proxy` (`docker-api-fault-proxy.js`) is test-only. It has
  no network, logs every Engine API call that passed the allowlist
  (`AUDIT POST /containers/<name>/start 204`), and in `failed-stop` answers the
  first stop of the backend with HTTP 500. The harness asserts on those audit
  lines and checks that nothing other than inspect, start, and stop of the
  mapped backend reached Docker. `happy-path` also checks that the socket
  proxy refuses container create and list with 403.

## Security

The test-only relay receives `/var/run/docker.sock`. Access to that socket is host-root-equivalent: run
this only on an isolated development or CI machine, never on an untrusted
shared Docker host. The fixture uses unique names and only removes resources
from its own generated Compose projects.

## Prerequisites

- Docker Engine with Linux containers and Docker Compose v2
- JDK 21 through 25
- At least 4 GB of free memory for Docker (two Minecraft servers run at once) and
  sufficient disk space for the pinned images
- Network access on the first run for images, Velocity, Purpur, and locked npm packages

No Minecraft or Microsoft account is required. The fixture is offline-mode and
disposable; that mode is test-only and does not change the public example.

## Run

```powershell
.\mvnw.cmd --batch-mode --no-transfer-progress clean verify -Prelease-candidate-e2e
```

```sh
./mvnw --batch-mode --no-transfer-progress clean verify -Prelease-candidate-e2e
```

Two scenarios run at a time, each in its own Compose project, and a failure in
one does not stop the others. On a small Docker host, set
`E2E_PARALLEL_SCENARIOS=1` to run them one after another; that needs about half
the memory and about twice the time.

The pinned Purpur server files are downloaded and patched once, in a cached
image build (`backend/Dockerfile`), and copied into the empty data volume of
each backend. The backend itself runs the stock image, starts from a stopped
container on the first join, and generates a new world.

`failed-stop` sets the length of a run. AutoStopper looks for idle servers once a
minute, so the first stop and its retry need two of those checks: at least two
minutes after Velocity starts. If a slow host needs more than about 55 seconds
for the first join, the scenario waits for one more check and takes a minute
longer, but still passes. Each `PASS` or `FAIL` line lists the time per phase.

The harness writes its candidate manifest and scenario evidence under
`target/release-candidate-e2e/evidence/`. Scenario work directories are always
cleaned. On failure, proxy/backend/client logs, the Engine API audit
(`docker-api-audit.log`), the socket-proxy
log, Compose state, inspections, and project-scoped resource listings remain
as evidence.

The scheduled workflow also exposes `workflow_call`; the protected-tag release
workflow added by issue #21 must call this gate before publishing the candidate.

# Security policy

## Reporting a vulnerability

Use GitHub's private vulnerability reporting so the report stays confidential while it is
assessed. On the repository's [Security tab](https://github.com/Criseda/AutoStopper/security),
select **Report a vulnerability**, fill in the affected version and impact, and submit. If private
vulnerability reporting is unavailable, email the maintainer at
[laurentiu.cristian.preda@gmail.com](mailto:laurentiu.cristian.preda@gmail.com) with
`AutoStopper security` in the subject line.

Do **not** open a public issue, pull request, or discussion for a suspected vulnerability, and do
not post proof-of-concept material publicly.

Include in the report:

- the exact AutoStopper release and download source;
- the Velocity runtime, proxy image, Java, and operating system involved;
- a minimal, redacted reproduction including the affected configuration;
- the observed and expected behavior; and
- an assessment of impact, including anything that could indicate a compromise of the Docker
  host.

## Response expectations

Reports are handled by a single maintainer on a best-effort basis. There is no guaranteed
acknowledgment or fix timeline. Do not share the report or any draft fix with others before the
maintainer agrees to disclosure; coordinated disclosure is preferred and will be arranged
individually for accepted reports.

## Scope

AutoStopper controls a Docker daemon. What a compromised proxy process or plugin can do with that
depends on the deployment, as documented in [`docs/security.md`](docs/security.md). With the socket
proxy from the examples, it can inspect, start and stop the listed containers. With the socket
mounted into Velocity, access is host-root-equivalent, and a compromise of the proxy is a compromise
of the Docker host. Reports
that rely on already-root access, or that require an attacker to have configuration or reload
permission, may be considered by design rather than treated as AutoStopper vulnerabilities.

## Supported versions

Only the current release receives security fixes. That release is
[3.0.2](https://github.com/Criseda/AutoStopper/releases/tag/3.0.2) at the time of writing; older
releases, including 1.1.2, 2.0.0, 2.1.0, 2.1.1, 2.2.0, 2.3.0, 2.3.1, 2.3.2, 3.0.0, and 3.0.1, are unsupported. Fixes are released as a new current release; there is
no separate security-patch line for older versions. Follow the [2.3.x to 3.0.0 migration
guide](docs/migration-2.3-to-3.0.0.md) (from 2.2.0, the [2.2.0 to 2.3.0
guide](docs/migration-2.2.0-to-2.3.0.md) first; from 1.1.2, the [1.1.2 to 2.0.0
guide](docs/migration-1.1.2-to-2.0.0.md) before that) and install only from GitHub or Modrinth releases,
verifying the published SHA-256 checksum.

## Incident response for operators

If an untrusted plugin or proxy container may have used the Docker socket, follow the incident
response steps in [`docs/security.md`](docs/security.md): isolate the host, preserve logs, rotate
credentials, rebuild from trusted sources, and audit before restoring service.

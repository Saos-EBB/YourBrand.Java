🇬🇧 English · [🇩🇪 Deutsch](README.de.md)

[![CI](https://github.com/Saos-EBB/YourBrand.Java/actions/workflows/ci.yml/badge.svg)](https://github.com/Saos-EBB/YourBrand.Java/actions/workflows/ci.yml)

# YourBrand.Java

A modular, multi-tenant community platform in Java 25: a small kernel starts one JVM per tenant, loads modules via `ServiceLoader`, and gives each module its own Postgres schema and database role. It is the Java rebuild of my TypeScript platform [YourBrand](https://github.com/Saos-EBB/YourBrand.TS), written to show the same product in a second language and a stricter architecture.

## In four lines

- **Why:** I wanted to build the same platform in Java to show that I am not tied to one language, and to separate the modules strictly: each module gets its own database role and schema.
- **What I built:** A kernel (HTTP, DB roles and migrations, jobs, events, WebSocket, pages, texts, settings, GDPR, mail, storage, field encryption) and ten modules on top: legal, auth, security, media, profile, connections, discover, chat, devseed, plus a demo template. A tenant picks its modules, texts and theme in one `tenant.json`.
- **The hard part:** Flaky CI. HTTP and WebSocket tests failed sporadically ("header parser received no bytes", "Broken pipe"), almost never locally. Root cause: the server rejects early (413, 403, WS close) without reading the body, and closes the connection. That gives a RST to a client still writing, a dead keep-alive connection reused by the JDK `HttpClient` (which only retries idempotent methods), and writes after the close frame. I fixed the tests (raw-socket header-only requests, paced WS flood, retry for POST on dead pooled connections) and left the server behaviour unchanged. The write-up is in [`docs/errors.md`](docs/errors.md).
- **Next:** Once myWebLib is done, I'll build three full clients with it and run the YourBrand load test against them for rate and performance tuning. Also open: cluster-wide presence and rate limits (both are per JVM today) and the open points in [`docs/decisions.md`](docs/decisions.md) (for example moderator access to flagged chat content).

Built with Claude Code as a helper. I decide, review and test.

## Features

- **Module isolation in the database:** every module gets its own schema and DB role with narrow column grants; sensitive tables use row-level security. An architecture test (`ModuleDependencyRulesTest`) fails the build if one `mod-*` depends on another. Modules talk through interfaces in `ports/` only.
- **Multi-tenancy by config:** one JVM per tenant, module list, texts (de/en), theme and limits in `tenants/<slug>/tenant.json`; an invalid file stops the start with exit code 1.
- **Security basics:** CSRF check via `Origin`, CSP, per-route body limits, rate limits, trusted-proxy aware client IP, no state change on GET, secrets only from environment variables (a startup error names the variable, never the value).
- **Field encryption** (AES-GCM with key rotation, row-bound AAD) and a keyed search hash; sensitive profile fields are stored encrypted with consent.
- **GDPR:** export and idempotent delete via hooks that every module registers.
- **Modules:** registration with mail verification and device confirmation, sessions, password reset; blocks, word filter, reports, cases, strikes and admin queue; photo/audio/video upload with magic-byte checks and transcoding (WebP, VP9/Opus, metadata stripped); profiles with distance buckets on a grid (never raw coordinates); discover (preferences, skips, ranking, swipe deck, grid); connections and matches; 1:1 chat with encrypted messages, read receipts, typing and presence over WebSocket.
- **Tests:** unit and integration tests against a real Postgres via Testcontainers; an end-to-end smoke test runs the whole core with all real modules.

## Tech stack

Java 25 · Maven (multi-module) · Javalin 7 (Jetty 12, virtual threads) · jte templates · PostgreSQL 19 · HikariCP · db-scheduler · Testcontainers · GitHub Actions

## Architecture

    app  (Main: load tenant.json, start kernel)
     └─ kernel  (HTTP, DB roles + migrations, jobs, events, WS, pages, GDPR, mail, storage, crypto)
         └─ mod-*  (legal, auth, security, media, profile, connections, discover, chat, devseed, demo)
              ↕ only via interfaces in ports/
         └─ one Postgres schema + one role per module

## Quick start

Requirements: JDK 25 (full JDK with `javac`), Maven 3.9+, Docker usable without `sudo` (tests start Postgres via Testcontainers), `libvips-tools` and `ffmpeg` for the media module.

```sh
mvn -B verify                              # build + all tests
cp .env.example .env                       # then set passwords, keys (see README.de / docs)
docker compose -f compose.dev.yml up -d    # dev database
set -a; . ./.env; set +a
java -jar app/target/app.jar               # tenant from YB_TENANT, default tenants/dev/tenant.json
curl localhost:7070/health
```

Keys are generated with `openssl rand -base64 32` (one call per key, written straight into `.env`). The dev tenant `dev` has seed users with a known password and logs mail tokens. Never use it as a real environment. Step-by-step click-through: [`docs/testen.md`](docs/testen.md).

## Known limits

The media module calls `ffmpeg` as a separate process; common distribution builds (including the one used for development) are GPL builds, and whether the VP9 patent licence covers commercial use is still open; details in [`NOTICE.md`](NOTICE.md).

## Documentation

Documentation is in German: [overview](docs/overview.md) · [decisions](docs/decisions.md) · [build log](docs/build-log.md) · [errors](docs/errors.md) · [AGENTS.md](AGENTS.md) (rules for contributors and coding agents).

## Compared to YourBrand (TypeScript)

Same product, different bet. The TypeScript version is a Next.js frontend with a NestJS backend. This one is server-rendered (jte), runs one JVM per tenant, and enforces module boundaries in the database and in a build-time architecture test instead of by convention. The UI was rebuilt from screenshots of the Next.js original.

## License

All rights reserved. The code is public so it can be read and reviewed; no permission is granted to use, copy, modify or distribute it. See [`LICENSE`](LICENSE). Third-party components keep their own licenses ([`NOTICE.md`](NOTICE.md)).

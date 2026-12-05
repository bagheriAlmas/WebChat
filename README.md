# WebChat

WebChat is a single-instance private messenger built with Java 21, Spring Boot, Spring Security, JPA, PostgreSQL, Flyway, and WebSocket/STOMP. The Spring application serves the REST API and STOMP endpoint. The Angular client is a separate workspace in `frontend/`. User profiles and authentication are separate from conversations, message handling, presence, and reconnect synchronization. JPA manages accounts, while relational projections and atomic updates use parameterized SQL for the chat workflows.

## Run locally

```sh
docker compose up -d --wait
./mvnw spring-boot:run
```

The API listens at `http://localhost:8080`. Use the REST examples below or start the Angular workspace. PostgreSQL listens on `127.0.0.1:5432`. Flyway runs at application startup. Hibernate validates the schema.

| Setting | Local default or behavior |
| --- | --- |
| `DB_URL` | `jdbc:postgresql://localhost:5432/webchat` |
| `DB_USERNAME`, `DB_PASSWORD` | `postgres`, `webchat-local` for the local Compose database |
| `JWT_SECRET` | Base64-encoded random key of at least 32 bytes. When unset locally, the key is generated at startup |
| `WS_ALLOWED_ORIGINS` | Comma-separated origins. Defaults to localhost and 127.0.0.1 on ports 8080 and 4200 |
| `WS_HEARTBEAT_MS`, `WS_INACTIVITY_SECONDS` | 10000 and 35 |
| `WS_PER_USER_LIMIT`, `WS_CONNECTION_LIMIT` | 5 and 1000 |
| `SPRING_PROFILES_ACTIVE` | Set to `production` for required credentials, signing key, HTTPS, and explicit HTTPS origins |
| `MANAGEMENT_METRICS_TOKEN` | Optional external secret of at least 32 characters for the protected metrics endpoint |

For production, terminate TLS in the application or at a trusted proxy. With a proxy, sanitize client-supplied forwarding headers and set `SERVER_FORWARD_HEADERS_STRATEGY=FRAMEWORK` so Spring sees the HTTPS scheme. Keep the management endpoint on a restricted network and send the separate metrics token in the `X-Management-Token` header to `GET /actuator/metrics`. Generate a signing key using `openssl rand -base64 32`. Back up PostgreSQL before an upgrade. Never edit past Flyway scripts. The first upgrade renames `accounts` to `users`, preserves account IDs and password hashes, and assigns existing accounts `user-<id>` usernames. Existing browser sessions must sign in again after that upgrade.

## Angular integration

The Angular workspace is in [frontend](frontend/). With the backend running,
start the frontend on port 4200.

```sh
cd frontend
npm ci
npm start
```

Open `http://localhost:4200`. Run `npm test` for the frontend tests and
`npm run build` for a production build in `frontend/dist/webchat/browser`.

Use relative URLs from Angular. In development, use this Angular CLI proxy
configuration and run `ng serve --proxy-config proxy.conf.json`. [Angular CLI proxy documentation](https://angular.dev/tools/cli/serve#proxying-to-a-backend-server)

```json
{
  "/api/**": {"target": "http://localhost:8080"},
  "/ws": {"target": "http://localhost:8080", "ws": true}
}
```

Serve Angular, `/api`, and the WebSocket upgrade at `/ws` under one HTTPS
origin in production. Set `WS_ALLOWED_ORIGINS` to that exact origin.

1. Register with `POST /api/auth/register`. Fetch `GET /api/auth/browser/csrf`
   for the JSON `headerName` and masked `token`. Keep that proof in memory for
   same-origin requests. Send it as the named header on mutating requests,
   including multipart uploads. The matching CSRF cookie is HttpOnly.
2. Send `{ "identifier": "alice", "password": "..." }` to
   `POST /api/auth/browser/login`. This sets the access and refresh cookies and
   returns `204`. Use `GET /api/users/me` to load the signed-in user.
3. On `401`, serialize attempts to `POST /api/auth/browser/refresh` (empty
   body and CSRF header) so concurrent requests and tabs do not replay a
   rotated refresh token. Retry the original request once after `204`.
   Route to Angular's login page if refresh returns `401`. Use
   `POST /api/auth/browser/logout` with the same CSRF header to revoke the session.
4. Fetch `GET /api/socket-csrf` for a fresh single-use ticket on each
   WebSocket connection. Pass it as the STOMP `X-XSRF-TOKEN` header.
   This ticket is separate from the HTTP CSRF proof.

## Attachments

The API accepts one attachment per message and an optional caption.
Supported inline formats include PNG, JPEG, GIF, WebP, MP3, WAV, Ogg audio,
WebM audio/video, and MP4. Other files are available as downloads. The browser
uses its own media decoders. Recording requires microphone permission and a
secure context (HTTPS or localhost). A prerecorded audio file can also be selected.

| Setting | Default |
| --- | --- |
| `ATTACHMENT_DIRECTORY` | `${user.home}/.webchat/attachments` on the application host |
| `ATTACHMENT_MAX_SIZE` | `50MB` per file |
| `ATTACHMENT_MAX_REQUEST_SIZE` | `51MB` per multipart request |

Use a writable, private, persistent filesystem for the application. If the
application runs in a container, mount that path as a persistent volume.
Keep PostgreSQL and the attachment directory in the same backup policy.
When increasing the file limit, also allow for multipart overhead in the request
limit and check the reverse proxy's request body limit.

Upload the multipart part named `file` to
`POST /api/conversations/{conversationId}/attachments`. The response contains an
`id`, filename, media type, kind, and size. Include that ID as `attachmentId`
in `/app/chat.send`. Reuse the same attachment ID and `clientMessageId` when
retrying a submission. The message projection includes attachment metadata.
Fetch content at `GET /api/conversations/{conversationId}/attachments/{id}`.

```sh
curl -H "Authorization: Bearer $ACCESS_TOKEN" -F "file=@photo.png" \
  http://localhost:8080/api/conversations/42/attachments
curl -H "Authorization: Bearer $ACCESS_TOKEN" -o photo.png \
  "http://localhost:8080/api/conversations/42/attachments/$ATTACHMENT_ID?download=true"
```

Use the same authentication as for message history. The endpoint supports byte
ranges and accepts `?download=true` to force a download. Unsent uploads expire
after 24 hours. Deleting a message for everyone revokes access immediately and
queues its file for cleanup.

## REST API

Use `Authorization: Bearer <accessToken>` for native clients. The browser uses HttpOnly cookies and a CSRF header for state-changing requests.

| Method | Path | Contract |
| --- | --- | --- |
| POST | `/api/auth/register` | `username`, `email`, `displayName`, `password`; returns 201 |
| POST | `/api/auth/login` | `identifier` (username or email), `password`; returns access and refresh tokens with expiry timestamps |
| POST | `/api/auth/refresh` | `refreshToken`; returns a rotated token pair |
| POST | `/api/auth/logout` | `refreshToken`; revokes the token family |
| GET, PATCH | `/api/users/me` | Own profile. PATCH accepts `displayName`, `bio`, and optional HTTPS `avatarUrl` |
| GET | `/api/users/search?q=ali&after=0&limit=20` | Public profiles. Use the last user ID as the next cursor |
| GET, POST | `/api/conversations` | List summaries or get/create a conversation with `{"userId":42}`. Page with the last `activityAt` and `id` as `before` and `beforeId` |
| GET | `/api/conversations/{id}` | Summary, peer profile, latest visible message, unread count, and permitted presence |
| GET | `/api/conversations/{id}/messages` | Latest-first history. Pass the last `sequenceNumber` as `beforeSequence` |
| GET | `/api/conversations/{id}/messages/{messageId}` | Current visible message projection and receipt status |
| GET | `/api/conversations/{id}/messages/lookup?ids=1,2` | Up to 100 current visible projections for synchronization |
| GET | `/api/conversations/{id}/messages/search?q=hello` | Matching visible text. Uses the same cursor as history |
| GET | `/api/sync` | User-stream watermark. Pass `after` to resume and keep `through` fixed while paging |
| GET | `/api/unread-count` | `{"count":3}` |
| GET | `/api/blocks` | Current user's blocked profiles, paged by user ID |
| PUT, DELETE | `/api/blocks/{userId}` | Block or unblock idempotently |
| GET | `/api/socket-csrf` | Same-origin authenticated browser requests obtain a single-use token for STOMP `CONNECT` |

```json
{"identifier":"alice","password":"example-password"}
```

Access tokens expire after 15 minutes. A refresh family expires after 30 days. Rotation retires the previous refresh token. Replay revokes the family, and revoked or disabled sessions cannot continue sending. Store native refresh tokens securely and serialize refresh attempts. A REST failure uses `application/problem+json`, for example:

```json
{"status":409,"code":"IDEMPOTENCY_CONFLICT","correlationId":"07b30f02-7d82-4c12-abb3-d0a6de7d79ed"}
```

## WebSocket

Connect to `/ws` using STOMP 1.2. Native clients supply `Authorization:Bearer <accessToken>` in the STOMP `CONNECT` frame. The browser uses its access cookie during the upgrade and sends `X-XSRF-TOKEN` on `CONNECT`. Send an allowlisted Origin from browser clients. An expired access token requires a fresh authenticated connection.

| SEND destination | JSON fields in addition to `correlationId`, `conversationId` |
| --- | --- |
| `/app/chat.send` | `clientMessageId` (UUID), `content`, optional `replyToMessageId` and `attachmentId`; a caption is optional when sending an attachment |
| `/app/chat.delivered` | `messageIds` (1–100 recipient message IDs) |
| `/app/chat.read` | `messageIds` or `throughSequence` |
| `/app/chat.typing` | `typing` (boolean) |
| `/app/chat.edit` | `messageId`, `content` |
| `/app/chat.delete` | `messageId`, `mode` (`DELETE_FOR_ME` or `DELETE_FOR_EVERYONE`) |

Subscribe to the exact destinations `/user/queue/messages`, `/user/queue/message-status`, `/user/queue/presence`, `/user/queue/typing`, `/user/queue/message-events`, and `/user/queue/errors`. Message, receipt, and edit/delete events carry change references and can include a current visible message projection. Reconcile from the REST stream and fetch current projections by ID. Presence sends `userId` and `state` (`online`, `lastSeenAt`). Typing sends `userId`, `conversationId` and `type` (`TYPING_STARTED` or `TYPING_STOPPED`).

```json
{"conversationId":17,"clientMessageId":"2c2e732c-bc58-41fd-93ca-9314b3b0fbe7","correlationId":"c9a99fbe-ce80-4be9-8aa2-839ee669ec86","content":"Hello"}
```

Example committed change notification:

```json
{"userId":42,"revision":88,"kind":"MESSAGE","conversationId":17,"messageId":234}
```

The sender gets a separate `SENT` response containing the original message ID, authoritative creation time, sequence, and current visible projection. Retry a timed-out send with the same client UUID and original payload. A submission error includes `code` and `correlationId`. Receipt timestamps are durable and only move forward. Browser pending and failed states are local.

## Schema and lifecycle

```mermaid
erDiagram
    USERS ||--o{ AUTH_SESSIONS : authenticates
    AUTH_SESSIONS ||--o{ REFRESH_TOKENS : rotates
    USERS ||--o{ CONVERSATION_MEMBERS : joins
    CONVERSATIONS ||--|{ CONVERSATION_MEMBERS : includes
    CONVERSATIONS ||--|| PRIVATE_CONVERSATION_PAIRS : identifies
    CONVERSATIONS ||--o{ MESSAGES : contains
    USERS ||--o{ MESSAGES : sends
    MESSAGES ||--o{ MESSAGE_RECEIPTS : tracks
    USERS ||--o{ MESSAGE_RECEIPTS : receives
    MESSAGES ||--o{ MESSAGE_USER_VISIBILITY : hides
    MESSAGES |o--o| MESSAGE_ATTACHMENTS : carries
    USERS ||--o{ MESSAGE_ATTACHMENTS : uploads
    CONVERSATIONS ||--o{ MESSAGE_ATTACHMENTS : scopes
    USERS ||--o{ BLOCKED_USERS : blocks
    USERS ||--o{ CHAT_CHANGES : synchronizes
```

The sorted pair table identifies a private conversation and serializes conflicting changes. Sequence numbers are scoped to conversations. Receipts belong to recipients. Global deletion clears stored message text while preserving the original sequence and identity. The conversation and membership tables can represent future group conversations independently of the private-pair table.

```mermaid
sequenceDiagram
    participant A as Sender
    participant S as STOMP application
    participant DB as PostgreSQL
    participant B as Recipient
    A->>S: SEND with clientMessageId
    S->>DB: Verify pair and store message, receipt, change references
    DB-->>S: Commit
    S-->>A: SENT with stable ID and sequence
    S-->>B: Private message change
```

```mermaid
sequenceDiagram
    participant B as Recipient
    participant S as STOMP application
    participant DB as PostgreSQL
    participant A as Sender
    B->>S: DELIVERED after receiving message
    S->>DB: Set delivered_at if absent
    DB-->>S: Commit
    S-->>A: Receipt change
```

```mermaid
sequenceDiagram
    participant B as Recipient
    participant S as STOMP application
    participant DB as PostgreSQL
    participant A as Sender
    B->>S: READ when displayed
    S->>DB: Set read_at and fill delivered_at if absent
    DB-->>S: Commit
    S-->>A: Receipt change
```

```mermaid
sequenceDiagram
    participant C as Client
    participant W as WebSocket gateway
    participant P as Presence registry
    C->>W: Upgrade and authenticated CONNECT
    W->>P: Register authenticated socket
    P-->>C: First socket marks user online
    C->>W: Heartbeats and commands
    W->>P: Disconnect, inactivity, expiration, or revocation
    P->>P: Last socket marks user offline and saves last seen
```

```mermaid
sequenceDiagram
    participant C as Reconnecting client
    participant W as WebSocket gateway
    participant R as Sync REST API
    C->>W: Subscribe to private queues
    C->>R: GET sync after saved revision
    R-->>C: Page through captured high-water mark
    W-->>C: Live notification triggers reconciliation
    C->>R: Read next page or current message projection
    C->>C: Apply by revision and message ID
```

Abrupt network loss is detected after heartbeat inactivity and a cleanup sweep. Presence and typing are intentionally ephemeral. The durable change stream retains references for at least seven days before pruning. Clients that receive `SYNC_RESET_REQUIRED` should clear cached content and reload summaries and history. WebSocket notifications may be missed or repeated. PostgreSQL supplies authoritative state.

## Test and operate

```sh
./mvnw clean verify
```

Docker is required for PostgreSQL Testcontainers. With Docker Desktop on macOS, set `DOCKER_HOST` to the active context socket if automatic discovery fails. In a restricted local registry, ensure the PostgreSQL 18.4 image is already present. If Ryuk cannot be pulled, use `TESTCONTAINERS_RYUK_DISABLED=true` only in a controlled local environment and clean up containers left by interrupted test runs.

The simple STOMP broker, presence, typing, and rate limits are scoped to one backend instance. A future multi-instance deployment needs coordinated presence/rate limits and a broker relay. The change stream already permits recovery from lost live notifications. User and message search use bounded database queries. Revisit text-search indexing when query measurements justify it.

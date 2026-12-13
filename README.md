# DevPilot

DevPilot is a local AI assistant for understanding a GitHub repository. You sign in with GitHub, index a public repository, and ask questions in plain English.
Each answer is based on the code that was retrieved, and each citation links to the exact lines on GitHub at the commit that was indexed.

This is a learning and portfolio project. It is not production software. The limits are listed below.

## Architecture

```
Your browser
   │  http://localhost:8095
   ▼
frontend (nginx serving Angular, Docker)        ← the only published port
   │  /api/**, /login/oauth2/**
   ▼
api-gateway (Docker)
   │  checks the session, sets X-DevPilot-User, and adds X-Gateway-Secret
   ├── auth-service      (Docker)  GitHub OAuth login, session, logout
   ├── repository-service      (Docker)  the only service that calls GitHub
   ├── indexing-service  (Docker)  jobs, chunks, embeddings, search
   └── chat-service      (Docker)  prompts, chat model, citation checks
          │
          ├── devpilot-db (Docker)  PostgreSQL 16 with pgvector
          └── Ollama (on the host)  nomic-embed-text, qwen2.5:3b
```
Only the frontend is published to the host. The gateway, the four services, and the database are reachable only inside Docker's private network. Ollama runs on the host, not in Docker, and the containers reach it through `host.docker.internal`.

### Ports

| Component              | Where it runs | Host port | Purpose                           |
|------------------------|---------------|-----------|-----------------------------------|
| edge (Angular + nginx) | Docker        | **8095**  | The only address users open       |
| api-gateway            | Docker        | none      | Session check and trusted headers |
| auth-service           | Docker        | none      | GitHub OAuth login                |
| repo-service           | Docker        | none      | GitHub API calls                  |
| indexing-service       | Docker        | none      | Jobs, chunks, search              |
| chat-service           | Docker        | none      | Answers and citations             |
| devpilot-db            | Docker        | none      | PostgreSQL with pgvector          |
| Ollama                 | Host          | 11434     | Local models                      |

Running the services from IntelliJ is still possible for development. In that mode, each service uses its own port (8081 to 8084 and 8095 for the gateway), as described in the Development section.

##  Key decisions

- **Microservices with clear boundaries.** Only repo-service talks to GITHUB. Only indexing-service touches the database. Only chat-service talks to the chat model. Each service can be tested alone.
- **Local models through Ollama.** No paid API. Embeddings and chat run on the developer's machine. Data never leaves it.
- **PostgreSQL with pgvector** for both normal data and vectors. One database instead of two.
- **Flyway migrations** for every schema change (`V1` creates the tables, `V2` adds per-user ownership). Existing migration files are never edited.
- **Replace, don't append, on reindex.** A reindex deletes the repository's old chunks and inserts new ones in one transaction, so old code never mixes with new.
- **Citations are checked by code.** The model may only cite labels that were given to it. Any other label is removed before the answer is returned.
- **Pinned commits in links.** Citations point to the commit that was indexed, so a link always shows the code that was actually retrieved.
- **Fail closed.** If auth-service is down, the gateway returns 401. If the model doesn't cite a real chunk, the citation is dropped.

## Ownership and isolation

Each indexed repository belongs to one GitHub user (`user_login`). The gateway decides who the user is, and the services filter every query by that user:

- The browser's own `X-DevPilot-User` header is always removed by the gateway.
- The gateway asks auth-service who owns the session cookie. No valid session means no data.
- Indexing-service looks up repositories by user, login, owner, and name. Another user's copy looks like a missing repository (404).
- Search only returns chunks that belong to the signed-in user's copy.

## Scores and experiments

Ten questions per repository. Retrieval counts a hit when the expected file is in the top 5 results. Chat strict counts a hit when the expected file is cited. Chat reviewed counts an answer as correct when it is right about the code, whatever file it cites.

| Measure                     | Repository       | Result | Notes                                               |
|-----------------------------|------------------|--------|-----------------------------------------------------|
| Retrieval, vector only      | DevPilot         | 3/10   |                                                     |
| Retrieval, hybrid           | DevPilot         | 7/10   | Current default                                     |
| Retrieval, hybrid           | spring-petclinic | 8/10   | Measured on the final code                          |
| Chat, strict                | DevPilot         | 7/10   | Measured before the test-fixture filter. Re-measure |
| Chat, reviewed              | DevPilot         | 7/10   | Counted by reading each answer                      |
| Chat, strict                | spring-petclinic | 8/10   | With qwen2.5:3b                                     |
| Retrieval, hybrid, held-out | DevPilot	      | 9/10   | Written before any runs, never used for tuning      |
| Chat, strict, held-out      | DevPilot         | 6/10   | Same set, same index                                |
| Chat, reviewed, held-out    | DevPilot         | 7/10   | Count from reading each answer                      |

**Read these numbers with care.** The DevPilot expected-file labels were corrected once, after the first run (`ChunkRetrieverService.java` to `ChunkRetriever.java`, `application.yml` to `application.properties`, `CodeChunkRepository.java` to `PostgresChunkStore.java`). So the DevPilot scores are optimistic. A held-out question set would give a fairer measure.
The held-out set was written before any retrieval or chat runs and was not used for tuning. It is a fairer measure than the tuned set, but ten questions are still a small sample, and both sets were measured on one index.

Every change was measured before it was kept.

| Experiment                                                                   | Result                                       | Decision                                        |
|------------------------------------------------------------------------------|----------------------------------------------|-------------------------------------------------|
| Query prefix `search_query:` on nomic-embed-text                             | No improvement                               | Reverted                                        |
| File path added before embedding each chunk                                  | Petclinic retrieval 7 to 8/10                | Kept                                            |
| Stricter citation format in the prompt                                       | Chat 0 to 5/10                               | Kept                                            |
| Hybrid search, first version (vector plus full-text, Reciprocal Rank Fusion) | Petclinic chat 5 to 3/10                     | Reverted                                        |
| Hybrid search, second version (repository name removed from keyword query)   | DevPilot retrieval 3 to 7/10, chat 2 to 3/10 | Kept as default; petclinic check recorded above |
| Sentence-level word-overlap citation checker                                 | Chat 5 to 3/10                               | Reverted, because it removed correct citations  |
| Softened refusal rule                                                        | Not-found rose 3 to 4, score 4 to 2/10       | Reverted                                        |
| Example-based rules with a neutral example                                   | Not-found fell 4 to 0                        | Kept                                            |
| Test fixtures excluded from indexing                                         | Evaluation text no longer cited as evidence  | Kept as a correctness fix                       |

## Evaluation

Retrieval (top 5, DevPilot):

```powershell
.\mvnw.cmd test -Dtest=ChunkRetrieverEvaluationTest -Deval.owner=Kunalsingh-Bais -Deval.repo=DevPilot -Deval.user=YOUR_LOGIN
```

Retrieval (top 5, petclinic, default target):

```powershell
.\mvnw.cmd test -Dtest=ChunkRetrieverEvaluationTest
```

Chat, opt-in, needs all services running:

```powershell
.\mvnw.cmd test -Dtest=ChatAnswerEvalTest -DchatEval=true -Deval.owner=Kunalsingh-Bais -Deval.repo=DevPilot -Deval.user=YOUR_LOGIN
```

Check the index before judging a score. A stale index scores against code that has changed. Re-index after each code change that affects the repository being measured.

## Limits

- **Measured on a small, partly tuned set.** Ten questions means one question is 10 points. Runs on identical code vary by 1 to 2 points.
- **Keyword matching is weak on class names.** A question about "chunks" does not match `CodeChunker`, because PostgreSQL treats the camel-case name as one word.
- **Correct answers can cite the wrong file.** The model sometimes cites a README for a code question. The reviewed score counts these as correct; the strict score does not.
- **Citations are checked for existence, not for content.** The code confirms that a label was given to the model, not that the sentence is supported by it. A word-overlap check was tried and removed correct citations.
- **The chat model is a 3B model on a 4 GB GPU.** It is the quality ceiling for this machine.
- **Every backend service checks a shared secret.** Auth-service, repo-service, indexing-service, and chat-service each reject any request without `GATEWAY_SHARED_SECRET`. Only the gateway holds the secret. The secret travels over plain HTTP on localhost, so it is safe only on one computer. A real deployment would need TLS, network isolation, and secret rotation.
- **Public repositories only**, with one shared `GITHUB_TOKEN` rate limit.
- **Answers can be out of date.** The dashboard compares the indexed commit with the latest default-branch commit and shows a warning when they differ. The check costs two GitHub requests each time a completed repository is opened. It covers only the default branch.
- **Runs on one machine by default.** Docker runs everything on your PC, and Ollama runs on the host. Answers depend on your RAM and GPU.
- **Not yet public.** The stack is reachable only from the machine it runs on. A public deployment needs HTTPS, a public callback URL, secure cookies, and per-user limits.
- **Ollama is outside the containers.** A missing model or a stopped Ollama shows up as a chat error, not as a failed container.

## Prerequisites

- Java 21, Node 24 (for Angular), Maven (the `mvnw` wrapper is included), Docker Desktop, and Ollama.
- A GitHub personal access token with public read access, and a GitHub OAuth App (callback URL `http://localhost:8095/login/oauth2/code/github`).

## Setup (Docker, recommended)

### Requirements

- Windows, macOS, or Linux with Docker (Docker Desktop on Windows and macOS)
- Ollama, installed on the host
- A GitHub personal access token (public read access) and a GitHub OAuth App
- About 4 GB of memory for Docker. On Windows, set it in `%UserProfile%\.wslconfig`:

  ```ini
  [wsl2]
  memory=4GB
  processors=4
  ```

### 1. Install the models on the host

```powershell
ollama pull nomic-embed-text
ollama pull qwen2.5:3b
```

If the containers can't reach Ollama, make it listen beyond localhost (`OLLAMA_HOST=0.0.0.0`), then restart Ollama.

### 2. Create a GitHub OAuth App

Set the **Authorization callback URL** to:

```text
http://localhost:8095/login/oauth2/code/github
```

Copy the Client ID and generate a client secret.

### 3. Create your `.env` file

Copy `.env.example` to `.env` at the project root, then fill in your values. `.env` is never committed.

### 4. Start the stack

```powershell
docker compose up -d --build
docker compose ps
```

The first build takes 5 to 15 minutes. Every service should show `Up`, and `devpilot-db` should show `healthy`.

### 5. Use it

Open `http://localhost:8095`, sign in with GitHub, index a public repository on the dashboard, wait for **Ready**, and ask a question.

### Useful commands

```powershell
docker compose logs --tail 50 chat-service   # one service's recent logs
docker compose restart indexing-service      # restart one service
docker compose down                          # stop everything, keep the database volume
```

Do not run `docker compose down -v` unless you want to delete the database.

### Development (optional)

Each service can also run from IntelliJ with its own run configuration, on the ports listed above. Set the same environment variables in each run configuration. Use `ng serve` in `Frontend/` for the Angular dev server with its proxy, which forwards `/api` to the gateway on port 8095.

## Environment variables

| Variable                | Used by                    | Purpose                                                            |
|-------------------------|----------------------------|--------------------------------------------------------------------|
| `DB_PASSWORD`           | database, indexing-service | PostgreSQL password. Set once, when the database volume is created |
| `GATEWAY_SHARED_SECRET` | every backend service      | Proves a request came through the gateway                          |
| `GITHUB_TOKEN`          | repository-service         | Raises the GitHub rate limit for repository calls                  |
| `GITHUB_CLIENT_ID`      | auth-service               | OAuth App client ID                                                |
| `GITHUB_CLIENT_SECRET`  | auth-service               | OAuth App client secret                                            |
| `PUBLIC_BASE_URL`       | auth-service               | Public address of the site, used for login redirects               |

Never commit real values. `.env.example` lists the names with placeholder values.

## Testing

```powershell
# Unit and integration tests for each backend service (run inside each service folder).
.\mvnw.cmd test

# Retrieval evaluation: needs Ollama and an indexed petclinic repository.
.\mvnw.cmd test -Dtest=ChunkRetrieverEvalTest

# Chat evaluation: opt-in, needs all services running.
.\mvnw.cmd test -Dtest=ChatAnswerEvalTest -DchatEval=true

# Angular unit tests (run inside frontend/).
ng test --watch=false
```

Evaluation tests skip themselves when their services aren't running, so `mvn test` stays green on any machine.

## Repository layout

```
DevPilot/
├── docker-compose.yml        The whole stack. Only the frontend is published
├── .env.example              Variable names with placeholder values
├── Backend/
│   ├── Api-gateway/          Session check, trusted headers, routes
│   ├── Auth-service/         GitHub OAuth login, session, logout
│   ├── Repository-service/   GitHub client, file list, file content, head commit
│   ├── Indexing-service/     Jobs, filter, chunker, embeddings, pgvector, search
│   └── Chat-service/         Prompt builder, citation checks, answer endpoint
├── Frontend/                 Angular app and its nginx config (fronted)
└── README.md
```

Each backend folder has a multi-stage `Dockerfile`. The database definition lives only in the root `docker-compose.yml`.

## What I learned building it

- Why each service exists, and where its boundary is. Splitting code into services is easy. Deciding what each one owns is the hard part.
- How pgvector stores and searches vectors, and why the embedding size (768) must match the column.
- Why a measured experiment beats a guess. Hybrid search looked promising and was reverted on evidence.
- How citations can be checked in code, even when the model's wording can't.
- How a gateway can enforce identity so that services don't have to handle GitHub login.

## Roadmap (not built)

- Per-user GitHub tokens, or a GitHub App for private repositories.
- Services that accept only gateway traffic, using a shared secret or signed JWTs.
- Streaming answers over Server-Sent Events.
- Docker images for every service, and a full Docker Compose setup.
# DevPilot

DevPilot is a local AI assistant for understanding a GitHub repository. You sign in with GitHub, index a public repository, and ask questions in plain English.
Each answer is based on the code that was retrieved, and each citation links to the exact lines on GitHub at the commit that was indexed.

This is a learning and portfolio project. It is not production software. The limits are listed below.

## Architecture

```
Browser (Angular, localhost:4200)
   |  relative URLs: /api/..., /login/...  (Angular dev proxy)
   ▼ 
API Gateway (8095)
   |  1. removes any X-DevPilot-User header the browser sent
   |  2. checks the session cookie with auth-service
   |  3. adds X-DevPilot-User: <github login>, or returns 401
   |--- /api/auth/**, /login/oauth2/**  ─► Auth Service (8084)  GitHub OAuth login, session, /me, logout
   |--- /api/repos/**                  ─► Repository Service (8081)  GitHub REST API (public repos only)
   |--- /api/indexing/**               ─► Indexing Service (8082)    jobs, chunking, embeddings, search
   |--- /api/chat/**                   ─► Chat Service (8083)        prompt, chat model, citations
                                             │
                    ┌────────────────────────┴───────────────┐
                    ▼                                        ▼
         PostgreSQL 16 + pgvector (Docker, 5433)       Ollama (11434)
         repositories, code_chunks, vectors            nomic-embed-text (embeddings)
                                                       qwen2.5:3b (chat)
```

### What each service does

| Service            | Port | Responsibility                                                                                                             |
|--------------------|------|----------------------------------------------------------------------------------------------------------------------------|
| Angular frontend   | 4200 | Login page, dashboard, chat screen, sign-out                                                                               |
| API Gateway        | 8095 | Single entry point. Checks the session and sets the trusted user header                                                    |
| Auth Service       | 8084 | GitHub OAuth login (OAuth App, `read:user` scope only), session cookie, logout with CSRF protection                        |
| Repository Service | 8081 | The only service that calls GitHub. Lists repositories, file lists, and file contents. Enforces size and binary-file rules |
| Indexing Service   | 8082 | Background indexing jobs, file filtering, chunking with line numbers, embeddings, pgvector storage, similarity search      |
| Chat Service       | 8083 | Gets the top code chunks, builds a prompt with labelled excerpts, validates citation labels, builds GitHub links           |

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
- **Services check a shared secret.** Only api-gateway knows `GATEWAY_SHARED_SECRET`. Indexing-service and chat-service reject any request without it, so the user header can't be forged from outside. Limits: the secret travels over plain HTTP on localhost, so it is safe only on one computer. Auth-service is not covered by the secret yet. A real deployment would need TLS and network isolation, and a rotated secret.
- **Public repositories only**, with one shared `GITHUB_TOKEN` rate limit.
- **Answers can be out of date.** The dashboard compares the indexed commit with the latest default-branch commit and shows a warning when they differ. The check costs two GitHub requests each time a completed repository is opened. It covers only the default branch.

## Prerequisites

- Java 21, Node 24 (for Angular), Maven (the `mvnw` wrapper is included), Docker Desktop, and Ollama.
- A GitHub personal access token with public read access, and a GitHub OAuth App (callback URL `http://localhost:8095/login/oauth2/code/github`).

## Setup

1. **Database.** From `infra/`, run `docker compose up -d`. The database listens on host port 5433.
2. **Models.** Run `ollama pull nomic-embed-text` and `ollama pull qwen2.5:3b`.
3. **Environment variables.** Set these in each service's run configuration. Never commit them.
    - `GITHUB_TOKEN` for repo-service
    - `GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET` for auth-service
4. **Start the services**, in this order: `repo-service` (8081), `indexing-service` (8082), `chat-service` (8083), `auth-service` (8084), `api-gateway` (8095).
5. **Start the frontend.** From `frontend/`, run `ng serve`, then open `http://localhost:4200`.
6. **Sign in**, then on the dashboard enter a githubOwner and repository name click **Index**. Wait until the status shows Ready, then ask a question. Repositories you index stay in your list after a refresh.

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
├── Backend/
|   ├── infra/                 Docker Compose for PostgreSQL with pgvector
|   ├── Api-gateway/           Spring Cloud Gateway (MVC), session check, header
|   ├── Auth-service/          GitHub OAuth login, session, logout
|   ├── Repo-service/          GitHub client, file list, file content
|   ├── Indexing-service/      jobs, filter, chunker, embeddings, pgvector store, search
|   ├── Chat-service/          prompt builder, citation check, answer endpoint
└── Frontend/                  Angular app: login, dashboard, chat, sign-out
└── README.md
```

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
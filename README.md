# aJent

[![Clojars Project](https://img.shields.io/clojars/v/org.clojars.pooriayousefi/ajent.svg)](https://clojars.org/org.clojars.pooriayousefi/ajent)

<img width="1670" height="941" alt="Clojure agent orchestration runtime banner" src="https://github.com/user-attachments/assets/51583131-742a-4075-a60c-3a2bb7dd1f0e" />

aJent is a Clojure/JVM agent runtime that connects OpenAI Responses and
Chat Completions-compatible endpoints to Model Context Protocol (MCP) tools. Select a persona,
provider, and model at startup. aJent discovers tools from the configured
servers, sends their schemas to the model, and returns tool results to the
model until it answers or reaches the turn limit.

## 2.6.0 preview — use your ChatGPT plan from the terminal

The development checkout adds a `chatgpt` provider for eligible accounts.
The published 2.5.0 JAR still uses API keys for OpenAI. This preview has
automated protocol tests. Live sign-in and model access depend on your
account and workspace.

| Provider | Authentication | Model selection |
| --- | --- | --- |
| `chatgpt` | Continue with ChatGPT and authorize plan usage | Run `ajent models` after signing in |
| `openai` | API key with separate API billing | Choose a preset in `cfg/ai_providers.json` |
| `local` | Your local inference server | Choose a configured local model |

### First session on macOS or Linux

From the checkout root, build the standalone JAR with Java 17+ and Leiningen.
The launcher runs the JAR in an interactive terminal so the local passphrase
can be read without echo. No native tools are required for this first session.

```sh
lein uberjar
export PATH="$PWD/bin:$PATH"
ajent login
ajent models
```

At first login, create a **local aJent passphrase** of at least 12 characters.
Use a unique passphrase. Enter your ChatGPT credentials only in the browser.
Review the requested permissions and approve plan usage if you want to enable
inference. Return to the terminal after the browser redirects to the loopback
address. Run the following only if `ajent models` lists this exact slug.

```sh
ajent --provider chatgpt --model gpt-6.3-astra --no-tools
```

Otherwise substitute an available slug from the first column. Type `quit`
to end the conversation. On Windows, use `java -jar target/ajent.jar` in
place of `ajent` from the project root. Use the same form on any platform
if the launcher isn't on your PATH.

### Accounts, usage and tools

| Command | Effect |
| --- | --- |
| `ajent accounts` | List local labels and show the active registration with an asterisk |
| `ajent login work` | Add a named registration or reauthorize it and make it active |
| `ajent login default` | Return to the original registration if you started with `ajent login` |
| `ajent usage` | Print the [usage settings link](https://chatgpt.com/settings/usage) |
| `ajent logout` | Attempt to revoke the active session and clear local tokens |
| `ajent logout work` | Sign out a specific registration |

Plan limits are shared. A usage-limit error stops the session. aJent never
switches from `chatgpt` to paid API keys automatically. Manage access and
credit settings in ChatGPT. If remote logout cannot be confirmed, disconnect
aJent there. The local registration and host identifier remain for later login.

The [credential vault](src/ajent/chatgpt/vault.clj) lives in
`~/.ajent/sessions.p12`. Enter its passphrase once per CLI invocation that
uses it. Keep it private. If you lose the passphrase, disconnect the app in
ChatGPT settings before replacing the vault. Never share the vault or
include it in a project.

For tool use, follow the native build steps below and review
[`cfg/mcp_servers.json`](cfg/mcp_servers.json) before removing `--no-tools`.
aJent sends conversation history, tool schemas and results to OpenAI.
Only enable trusted servers. The plan adapter streams text, waits for
`response.completed`, then uses the same MCP approval and execution path
as the other providers. A broken stream cannot dispatch partial calls.

**Source guide.** Start with [OAuth and identity verification](src/ajent/chatgpt/oauth.clj),
then follow [session renewal](src/ajent/chatgpt/session.clj),
[model discovery and streamed responses](src/ajent/chatgpt/plan.clj) and the
[protocol tests](test/ajent/chatgpt_test.clj). See OpenAI's
[open-source integration guide](https://developers.openai.com/siwc/token-sharing-open-source)
for eligibility and current preview restrictions.

## New in 2.5.0 — GPT-6.3 Astra with MCP tools

**Give [GPT-6.3 Astra](https://developers.openai.com/api/docs/models/gpt-6.3-astra)
a code review task from your terminal.** With the Git and file servers enabled,
Astra can inspect a diff, request the surrounding source, and use the results
to explain a regression. aJent runs the tools, matches each result to its
request, and sends the results back to Astra for the next step.

Switch between Astra and a local model with the same persona and MCP
configuration. aJent selects the OpenAI Responses API for Astra and keeps
Chat Completions for existing providers.

[Download aJent 2.5.0](https://github.com/pooriayousefi/ajent/releases/tag/2.5.0)
· [Run Astra](#run-gpt-63-astra) · [Configure MCP servers](#mcp-servers)

## Quick start

You need Java 17 or newer, Leiningen, Git, Make, and a C++20 compiler for the
bundled servers. For offline use, start an OpenAI-compatible model server separately. The
default local model entry expects `gpt-oss-20b` at `http://127.0.0.1:8080/v1`.
Adjust the model name and endpoint in `cfg/ai_providers.json` to match your server.

```sh
git clone --recurse-submodules https://github.com/pooriayousefi/ajent.git
cd ajent
make -C tools
lein test
lein run --agent orchestrator --provider local --model gpt-oss-20b
```

For hosted inference, export `GROQ_API_KEY` in your shell and run the
following from the same checkout. No local model server is needed.

```sh
lein run --provider groq --model openai/gpt-oss-120b --temperature 0.3
```

Run `lein run --help` to see configured models. Model IDs are examples.
Check availability with your provider. Hosted models receive your prompts,
history, tool definitions and tool results. Review enabled servers first.
For fully offline use, select a local endpoint and use only local tools.

For an existing checkout, initialize the nested submodules with
`git submodule update --init --recursive` before building the tools. Run
aJent from the repository root so the `cfg/` files and relative server
paths resolve. Type `exit` or `quit` to leave the console.

### Run GPT-6.3 Astra

Set `OPENAI_API_KEY` in your environment using an OpenAI API account with
access to Astra. **OpenAI API usage is billed separately from ChatGPT Plus.**
See [API pricing](https://openai.com/api/pricing/). Each tool round can
trigger another model request.

**Try a chat first.** With Java 17 or newer, unzip the release ZIP and run
this command from the directory containing `ajent.jar` and `cfg/`. You can
skip the native build and the local model server.

```sh
java -jar ajent.jar --provider openai --model gpt-6.3-astra --no-tools
```

**Review a local change.** From a source checkout, build the servers as shown
in [Quick start](#quick-start). Review [the MCP configuration](cfg/mcp_servers.json)
and enable only the tools you want to expose. Tool results, including source
code returned by file or Git tools, are sent to OpenAI.

```sh
lein run --provider openai --model gpt-6.3-astra --agent code-reviewer
```

Try this prompt from the repository root, replacing the path with your own.

> Review the unstaged changes in /absolute/path/to/repository. Read the
> surrounding functions where needed. Report the highest-risk regression
> first, cite the file and line, and suggest one test that would catch it.
> Leave the working tree unchanged.

The release ZIP starts with an empty MCP registry. For tool access, configure
your own servers or use the source checkout above.

#### Tune Astra and follow a tool call

The [Astra preset](cfg/ai_providers.json) selects `"api": "responses"`.
It uses medium reasoning effort, a 16,384-token output budget (including
reasoning), and a five-minute socket timeout. Change `reasoning-effort` in
the model entry to `low`, `medium`, `high`, `xhigh` or `max`. Omit
`--temperature` for Astra. Model access and billing depend on your API account.

The [Responses adapter](src/ajent/responses.clj) requests `store: false`.
It sends the current history, including opaque reasoning items, with each
request. Tool outputs are matched using `call_id`. aJent executes local MCP
tools through its existing approval and dispatch code. OpenAI-hosted tools
are outside this adapter's scope.

For a worked example, the [round-trip test](test/ajent/responses_test.clj)
simulates two function calls in one response. It checks that the next request
contains the original items in order and returns the right result for each ID.

### Other OpenAI models

```sh
lein run --provider openai --model gpt-6-luna --no-tools
lein run --provider openai --model gpt-6-luna --agent code-reviewer
```

The [Chat Completions adapter](src/ajent/chat_completions.clj) remains the
default for all entries without an `api` setting. For OpenAI it uses
`max_completion_tokens`. The [GPT-6 Luna](https://developers.openai.com/api/docs/models/gpt-6-luna)
preset sends `reasoning_effort` set to `none` when tools are advertised,
as required by Chat Completions. Without tools, the provider chooses the
reasoning effort. The legacy GPT-4o entry is retained for compatibility.

### Chat without MCP

For model-only sessions you can skip the native build and start with just
Java, Leiningen, and the configuration files. With a local server running:

```sh
lein run --provider local --model gpt-oss-20b --no-tools
```

For the original online-aJent setup, set `ZHIPU_API_KEY` in the environment
and select the Zhipu model explicitly. This preset keeps the original
4,096-token output budget and limit of 40 iterations per turn.

```sh
lein run --provider zhipu --model glm-4-plus --temperature 0.7 --no-tools
```

To use the original workbench with MCP enabled, build the tools first and run:

```sh
lein run --provider zhipu --model glm-4-plus --workspace "$HOME/OnlineaJentWorkbench"
```

The optional workspace is created if missing. Its absolute path is included
in the system prompt. This guides file operations but does not restrict access.
Use OS permissions or an isolated environment to enforce boundaries.
With `--no-tools`, aJent ignores the workspace, skips MCP startup and rejects
unexpected tool requests. The old REST `registry.txt` is not read. Configure
MCP servers in `cfg/mcp_servers.json`.

## How a turn works

1. aJent loads the selected system prompt and model settings, starts or
   connects to the enabled MCP servers, and discovers their tools.
2. It sends the prompt, conversation history, and tool schemas to the
   configured endpoint (`/responses` or `/chat/completions`).
3. If the model requests tools, aJent resolves each tool to its server. It
   checks whether the call requires approval before dispatching approved calls
   concurrently.
4. It returns each result with the matching tool-call ID and asks the model
   to continue. A final response or the iteration limit ends the turn.

The console shows when aJent is waiting for the model, preparing and running
tool calls, and receiving observations. API-key and local presets are
non-streaming. ChatGPT plan sessions stream text. aJent applies a sliding history window and limits the size of
tool observations retained in context.

The [mcp.clj](https://github.com/pooriayousefi/mcp.clj) dependency handles MCP
transport, discovery, and the OpenAI-compatible tool adapter. The native
servers under `tools/` are pinned Git submodules and use
[mcpxx](https://github.com/pooriayousefi/mcpxx).

## Configuration

aJent follows the [SAURON](https://github.com/pooriayousefi/sauron) file layout
and startup flags. Configuration paths are relative to the working directory.

| File | What to configure |
| --- | --- |
| [`cfg/ai_providers.json`](cfg/ai_providers.json) | Provider names, models, endpoint URLs, and optional API key environment variables |
| [`cfg/system_prompts.json`](cfg/system_prompts.json) | Persona names mapped to system prompt strings |
| [`cfg/mcp_servers.json`](cfg/mcp_servers.json) | MCP server names and stdio and HTTP transport settings |

### Providers and personas

Each entry in the `providers` array contains a `name` and a `models` array.
Each model has a `model-name` and a full API `base-url`, including any
version path. Set `temp` and `max-tokens` on the model entry as needed.
For authenticated endpoints, set `api-key-env` on the provider or model
and export that variable before launch. The model's setting takes precedence.
Set `mode` to `online` for hosted APIs or `local` for local servers.
Only online mode falls back to `AJENT_API_KEY`. Local servers receive
credentials only when explicitly configured with their own `api-key-env`.
There is no automatic failover to an online provider.

Use `--provider NAME` and `--model NAME` to select the configured pair.
Add a named prompt to `cfg/system_prompts.json` and select it with
`--agent NAME`. The default is `orchestrator`. A persona changes the system
prompt and uses the same configured tool registry.

Built-in personas are `orchestrator`, `cybersentinel` (defensive security),
`system-observer`, `resume-specialist`, `education-advisor`, `code-reviewer`,
`qa-engineer`, `project-planner`, and `git-specialist`.

```sh
lein run --agent code-reviewer --provider local --model gpt-oss-20b
```

### MCP servers

Each entry in `mcp_servers` has a unique `name` and two transport sections.
Each section has a boolean `enable` field.

| Enabled transports | Behavior |
| --- | --- |
| Stdio | Launches `command stdio` followed by `args`. Passes `env` to the child. |
| HTTP | Connects to an existing Streamable HTTP server at `http://HOST:PORT/mcp`. |
| Stdio and HTTP | Launches `command both HOST PORT` followed by `args` and communicates through stdio. |
| Neither | Skips the entry. |

The default configuration starts nine servers over stdio and exposes 99 tools
across file, directory, shell, time, Git, random-number, statistics, memory,
and utility operations. An enabled server that fails to start or discover
tools produces a startup error naming that server. Set `mcp_servers` to
`[]` for model-only chat.

The shell entry sets `MCPXX_SHELL_ENABLED=1` under `transports.stdio.env`.
Set both transport flags to `false` to skip the shell server. Tool operations
run with the server process's permissions. The interactive approval check
prompts for every `run_command`, `delete_file` and `delete_directory` call.
Other tools can have side effects. Enable only trusted servers with the
permissions they need. The CLI masks inherited variables ending in
`_API_KEY` and the selected provider key variable for stdio children.
Explicit server environment settings take precedence. Other environment
variables are inherited.

### Runtime limits

Set these optional values on a provider or model. Model settings take
precedence. The table gives defaults for the flag-based CLI.

| Setting | Default | Purpose |
| --- | ---: | --- |
| `timeout` | 120000 | Connection and socket inactivity timeouts in milliseconds |
| `max-attempts` | 3 | Total attempts for HTTP 429, 500, 502, 503, 504 and 529 |
| `max-parallel-tools` | 8 | Calls per batch, capped at 32 |
| `max-iterations` | 20 | Model requests per turn, excluding HTTP retries |
| `history-window` | 20 | Recent messages retained between turns |
| `max-observation-chars` | 4000 | Characters retained per tool result before a truncation notice |

Online endpoints require HTTPS. Use the final API base URL because redirects
are disabled. A local provider can point to a network server. For offline
operation, verify that all configured endpoints and tools stay local.

### Upgrading an older checkout

Keep a copy of any customized settings before updating. Move server entries
to `cfg/mcp_servers.json`. For a legacy stdio command array, move its first
element to `transports.stdio.command` and the rest to `args` under the same
section. Move `env` there as well. For a standard HTTP endpoint, put its host
and port under `transports.http`. Legacy flat entries still work for custom
URLs or headers when placed in `cfg/mcp_servers.json`.

The positional commands use the same catalog. For example, run
`lein run local http://127.0.0.1:8080 gpt-oss-20b` or `lein run online groq`.
The latter uses `default-model` or the first listed model. The positional
commands still accept an optional root `providers.json` for legacy overrides.
Use `cfg/ai_providers.json` for settings shared by both command styles.

## Standalone JAR and library dependency

```sh
lein uberjar
java -jar target/ajent.jar --version
java -jar target/ajent.jar --provider local --model gpt-oss-20b
```

When upgrading, merge the new Astra model entry into your external
`cfg/ai_providers.json` if you maintain a custom copy.

The standalone JAR includes JVM dependencies. It reads the external `cfg/`
files and launches the compiled native tools from their configured paths.

Download [aJent 2.5.0](https://github.com/pooriayousefi/ajent/releases/tag/2.5.0)
for a prebuilt JAR. The ZIP includes the standalone JAR and configuration
with an empty MCP registry. Build and configure native MCP servers separately.

To use [aJent from Clojars](https://clojars.org/org.clojars.pooriayousefi/ajent)
in another Leiningen project, add this entry to `:dependencies`:

```clojure
[org.clojars.pooriayousefi/ajent "2.5.0"]
```

The Clojars artifact is the library JAR. Build the standalone JAR with
`lein uberjar` when you want to run aJent directly with Java.

## License

Copyright © 2026 Pooria Yousefi. Distributed under the Eclipse Public License 2.0.

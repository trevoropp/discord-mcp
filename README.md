<div align="center">
  <img src="assets/img/Discord_MCP_full_logo.svg" width="60%" alt="DeepSeek-V3" />
</div>
<hr>
<div align="center" style="line-height: 1;">
    <a href="https://github.com/modelcontextprotocol/servers" target="_blank" style="margin: 2px;">
        <img alt="MCP Server" src="https://badge.mcpx.dev?type=server" style="display: inline-block; vertical-align: middle;"/>
    </a>
    <a href="https://discord.gg/5Uvxe5jteM" target="_blank" style="margin: 2px;">
        <img alt="Discord" src="https://img.shields.io/discord/936242526120194108?color=7389D8&label&logo=discord&logoColor=ffffff" style="display: inline-block; vertical-align: middle;"/>
    </a>
    <a href="https://github.com/SaseQ/discord-mcp/blob/main/LICENSE" target="_blank" style="margin: 2px;">
        <img alt="MIT License" src="https://img.shields.io/github/license/SaseQ/discord-mcp" style="display: inline-block; vertical-align: middle;"/>
    </a>
</div>


## 📖 Description

A [Model Context Protocol (MCP)](https://modelcontextprotocol.io/introduction) server for the Discord API using [(JDA)](https://jda.wiki/),
designed to integrate Discord bots with MCP-compatible applications such as Claude, ChatGPT etc. It allows AI assistants to interact with 
Discord by managing channels, sending messages, and retrieving server information. Ideal for building powerful Discord automation and AI-driven workflows.


## 🔬 Installation

### ► 🐳 Docker Installation (Recommended)

> [!NOTE]
> Docker installation is required. Full instructions can be found on [docker.com](https://www.docker.com/products/docker-desktop/).

#### 1) Set local env variables
```bash
export DISCORD_TOKEN="YOUR_DISCORD_BOT_TOKEN"
export DISCORD_GUILD_ID="OPTIONAL_DEFAULT_SERVER_ID"
export SPRING_PROFILES_ACTIVE=http
```

> [!IMPORTANT]
> Instructions for creating a Discord bot and retrieving its token can be found [here](https://discordjs.guide/legacy/preparations/app-setup).

> [!TIP]
> The `DISCORD_GUILD_ID` env variable is optional.
> 
> When provided, it sets a default Discord server ID so any tool that accepts a `guildId` parameter can omit it.

#### 2) Run the Docker container
```bash
docker run -d -i \
  --name discord-mcp \
  --restart unless-stopped \
  -p 8085:8085 \
  -e SPRING_PROFILES_ACTIVE \
  -e DISCORD_TOKEN \
  -e DISCORD_GUILD_ID \
  saseq/discord-mcp:latest
```

Default MCP endpoint URL (HTTP profile): `http://localhost:8085/mcp`

<details>
    <summary style="font-size: 1.35em; font-weight: bold;">
        🐋 Docker Compose Installation
    </summary>

#### 1) Clone the repository
```bash
git clone https://github.com/SaseQ/discord-mcp
```

#### 2) Go to the project directory
```bash
cd discord-mcp
```

#### 3) Create local runtime env
```bash
cat > .env <<EOF
SPRING_PROFILES_ACTIVE=http
DISCORD_TOKEN=<YOUR_DISCORD_BOT_TOKEN>
DISCORD_GUILD_ID=<OPTIONAL_DEFAULT_SERVER_ID>
EOF
```

#### 4) Start one shared MCP server container
```bash
docker compose up -d --build
```

#### 5) Verify
```bash
docker ps --filter name=discord-mcp
curl -fsS http://localhost:8085/actuator/health
```

> [!TIP]
> You do not need to set `LOGGING_PATTERN_CONSOLE` manually.
> Logging is configured automatically for both `http` and legacy `stdio` modes.

Default MCP endpoint URL (HTTP profile): `http://localhost:8085/mcp`

Health endpoint (Actuator): `http://localhost:8085/actuator/health`

</details>

<details>
    <summary style="font-size: 1.35em; font-weight: bold;">
        🔧 Manual Installation
    </summary>

#### 1) Clone the repository
```bash
git clone https://github.com/SaseQ/discord-mcp
```

#### 2) Build the project

> NOTE: Maven installation is required to use the mvn command. Full instructions can be found [here](https://www.baeldung.com/install-maven-on-windows-linux-mac).

```bash
cd discord-mcp
mvn clean package # The jar file will be available in the /target directory
```

#### 3) Configure AI client
Run the JAR as a long-running server:

```bash
DISCORD_TOKEN=<YOUR_DISCORD_BOT_TOKEN> \
DISCORD_GUILD_ID=<OPTIONAL_DEFAULT_SERVER_ID> \
SPRING_PROFILES_ACTIVE=http \
java -jar /absolute/path/to/discord-mcp-1.0.0.jar
```

> NOTE: The `DISCORD_GUILD_ID` environment variable is optional. When provided, it sets a default Discord server ID so any tool that accepts a `guildId` parameter can omit it.

Default MCP endpoint URL (HTTP profile): `http://localhost:8085/mcp`

</details>

## 🔗 Connections

### ► 🗞️ Default config.json Connection

Recommended (HTTP singleton mode):
```json
{
  "mcpServers": {
    "discord-mcp": {
      "url": "http://localhost:8085/mcp"
    }
  }
}
```

Legacy mode (stdio, starts a new process/container per client session):
```json
{
  "mcpServers": {
    "discord-mcp": {
      "command": "docker",
      "args": [
        "run",
        "--rm",
        "-i",
        "-e",
        "DISCORD_TOKEN=<YOUR_DISCORD_BOT_TOKEN>",
        "-e",
        "DISCORD_GUILD_ID=<OPTIONAL_DEFAULT_SERVER_ID>",
        "saseq/discord-mcp:latest"
      ]
    }
  }
}
```

<details>
    <summary style="font-size: 1.35em; font-weight: bold;">
        ⌨️ Claude Code Connection
    </summary>

Recommended (HTTP singleton mode):
```bash
claude mcp add discord-mcp --transport http http://localhost:8085/mcp
```

Legacy mode (stdio, starts a new process/container per client session):
```bash
claude mcp add discord-mcp -- docker run --rm -i -e DISCORD_TOKEN=<YOUR_DISCORD_BOT_TOKEN> -e DISCORD_GUILD_ID=<OPTIONAL_DEFAULT_SERVER_ID> saseq/discord-mcp:latest
```

</details>

<details>
    <summary style="font-size: 1.35em; font-weight: bold;">
        🤖 Codex CLI Connection
    </summary>

```bash
codex mcp add discord-mcp --url http://localhost:8085/mcp
codex mcp list
```

</details>

<details>
    <summary style="font-size: 1.35em; font-weight: bold;">
        🦞 OpenClaw Connection
    </summary>

Run this command:
```bash
openclaw mcp set discord-mcp '{"url":"http://localhost:8085/mcp","transport":"streamable-http"}'
openclaw mcp list
```

OR

Pasting the following configuration into your OpenClaw `~/.openclaw/config.json` file:
```json
{
  "mcp": {
    "servers": {
      "discord-mcp": {
        "url": "http://localhost:8085/mcp",
        "transport": "streamable-http"
      }
    }
  }
}
```

</details>

<details>
    <summary style="font-size: 1.35em; font-weight: bold;">
        🖲 Cursor Connection
    </summary>

Go to: `Settings` -> `Cursor Settings` -> `MCP` -> `Add new global MCP server`

Pasting the following configuration into your Cursor `~/.cursor/mcp.json` file is the recommended approach. You may also install in a specific project by creating `.cursor/mcp.json` in your project folder. See [Cursor MCP docs](https://docs.cursor.com/context/model-context-protocol) for more info.
```json
{
  "mcpServers": {
    "discord-mcp": {
      "url": "http://localhost:8085/mcp"
    }
  }
}
```

</details>

<details>
    <summary style="font-size: 1.35em; font-weight: bold;">
        🚀 n8n Connection
    </summary>

#### Connect in n8n
1. Open n8n and add an **MCP Client** node.
2. Choose **HTTP** or **Streamable HTTP** transport (depending on your n8n version/node options).
3. Set the server URL to: `http://localhost:8085/mcp`
4. Save the node and test the connection.
5. After connecting, you can use the available Discord tools exposed by `discord-mcp` inside your workflow.

#### Notes
- If n8n is running in Docker, `localhost` may point to the n8n container itself, not your host machine.
- In that case, use the Docker service name or another reachable host, for example: `http://discord-mcp:8085/mcp`

</details>

<details>
    <summary style="font-size: 1.35em; font-weight: bold;">
        🖥 Claude Desktop Connection
    </summary>



STDIO local config (Default, legacy):
> Past the following configuration into your Claude Desktop `claude_desktop_config.json` file.
```json
{
  "mcpServers": {
    "discord-mcp": {
      "command": "docker",
      "args": [
        "run",
        "--rm",
        "-i",
        "-e",
        "DISCORD_TOKEN=<YOUR_DISCORD_BOT_TOKEN>",
        "-e",
        "DISCORD_GUILD_ID=<OPTIONAL_DEFAULT_SERVER_ID>",
        "saseq/discord-mcp:latest"
      ]
    }
  }
}
```

Remote MCP Connector:
1. Open Claude Desktop and go to `Settings` -> `Connectors`.
2. Add a custom connector and set MCP URL to your server endpoint (for example `https://<PUBLIC_HOST>/mcp`).
3. Save and reconnect.

> Claude Desktop remote connectors are managed via Connectors UI (not `claude_desktop_config.json`).
> `http://localhost:8085/mcp` is reachable only from your machine. For Claude Desktop remote connectors, expose the endpoint with public HTTPS (for example tunnel/reverse proxy).

</details>


## 🛠️ Available Tools

#### Server Information
- [`get_server_info`](): Get detailed discord server information

#### User Management
- [`get_user_id_by_name`](): Get a Discord user's ID by username in a guild for ping usage `<@id>`
- [`send_private_message`](): Send a private message to a specific user
- [`edit_private_message`](): Edit a private message from a specific user
- [`delete_private_message`](): Delete a private message from a specific user
- [`read_private_messages`](): Read private message history from a specific user (includes attachment metadata, supports `count` 1-100 and optional cursor: `before` or `after` or `around`)
- [`check_dm_inbox`](): List DMs received by the bot since it started (unread only by default, marked read on return); optional `fromUserId` filter
- [`list_dm_conversations`](): The bot's DM conversations from its own archive (not only since the last restart), newest first, with who wrote last and whether each is waiting on an answer; `guildId`, `withinHours`, `limit`, `waitingOnly`
- [`get_dm_last_messages`](): The latest DMs with up to 25 people in one call, from the archive, instead of one read per person

> [!NOTE]
> Discord does not let a bot list or poll its DMs, so the inbox is filled by a live listener (most recent 3000 messages, oldest dropped first). A DM is marked read automatically when its webhook push is accepted (2xx) or when the bot replies to that user, so `check_dm_inbox` with the default `unreadOnly=true` returns only DMs no agent has received. Set `INBOX_FILE` to a path on persistent storage (e.g. `/data/dm-inbox.txt` on a mounted volume) to keep it across restarts; without it the inbox is memory-only.
> To be notified of messages immediately instead of polling, give each server its own webhook: `WEBHOOK_URL_<guildId>` and `WEBHOOK_SECRET_<guildId>` (the secret is sent in the header named by `WEBHOOK_SECRET_HEADER`, default `X-Webhook-Secret`). A server message that mentions the bot, or lands in a channel listed in `WEBHOOK_CHANNEL_IDS` (comma-separated channel IDs), is POSTed to that server's webhook as `"type":"channel_message"`. A DM (`"type":"dm_received"`) goes to exactly one server's webhook: the one set for that user in `WEBHOOK_DM_OVERRIDES` (`userId:guildId,...`), otherwise the first server in `WEBHOOK_DM_PRIORITY` (comma-separated guild IDs) the sender belongs to. Every payload includes `routedGuildId`, `routedGuildName` and `memberGuildIds` (all routed servers the sender is in) so an agent can hand a message to the right business. Edits are sent as `"type":"message_edited"`. Network errors and 5xx responses are retried once after 5 seconds; 4xx responses are logged with the response body and not retried. Bursts are coalesced: the first message from a sender starts a hold of `WEBHOOK_COALESCE_SECONDS` (default 45; 0 disables) and anything more they send in that window goes out as one push, with `content` joined by newlines plus `messageIds` and `messageCount`. Messages that @mention the bot are pushed immediately. Delivery is at-least-once: a slow receiver (over 15 s) can be retried after it already accepted the push, so receivers should treat `messageId` as the idempotency key and acknowledge quickly.
>
> **Watched channels.** `WEBHOOK_CHANNEL_IDS` only seeds the watch list the first time; after that the list is saved next to the inbox (or at `WATCH_FILE`) and edited at runtime with `set_channel_watch`. Each watched channel has a mode. `fast`: each sender's messages go out after the short per-sender hold. `batched`: the push waits until the channel has been quiet for `WEBHOOK_BATCH_QUIET_SECONDS` (default 120), at most `WEBHOOK_BATCH_MAX_SECONDS` (default 300) after the first message, and carries the whole exchange with `batched:true`, `senderCount` and a `messages` array (`messageId`, `userId`, `from`, `at`, `text`, `attachments` per message). `slow`: the same with `WEBHOOK_SLOW_QUIET_SECONDS` (default 600) and `WEBHOOK_SLOW_MAX_SECONDS` (default 1800), except that a message that looks addressed to the bot (a question mark, "can you", "please", the bot's name) is pushed at once together with what the channel was holding. A mention, a reply to the bot or an urgent keyword is pushed at once in every mode and carries the same channel's held messages; holds in other channels keep their own timers. An acknowledgement-only message ("ok", "thanks", an emoji; never "yes", "no" or "done") does not start a wake: it joins a hold that is already open, otherwise it is delivered as `heldMessages` on the server's next push. It is pushed normally when it replies to the bot or the bot posted in that channel in the last 30 minutes. `WEBHOOK_ACK_FILTER=off` disables this. `get_push_stats` reports pushes and avoided wakes per server, channel and type per day. Threads follow their parent channel (`parentChannelId`/`parentChannelName` in the payload).
>
> **Immediate wakes.** DMs still wake the routed agent (with the existing per-sender coalesce unless the DM is urgent). `@mentions`, replies to the bot, urgent keywords, and approve/decline reactions on the bot's own messages still wake at once. If one of those arrives while a channel batch is held, held messages from the same channel are included in that push and other held channel batches for the server are flushed with it.
>
> **Urgent keywords.** A message containing any word in `WEBHOOK_URGENT_KEYWORDS` (comma-separated, whole words; a safety-oriented default list is built in; `off` disables) is pushed at once from any channel or DM, watched or not, with `urgent:true` and `matchedKeyword`.
>
> **Other events.** `channel_created`, `channel_renamed`, `channel_deleted`, `server_renamed`, and `reaction_added` when someone reacts to one of the bot's own messages with an emoji in `WEBHOOK_REACTION_EMOJIS` (default ✅ and ❌; payload has `decision`: `approved`/`declined`). In server channels only approvers count: `WEBHOOK_APPROVER_IDS`, holders of the role named by `WEBHOOK_APPROVER_ROLE` (default `Full Access`), administrators and the owner. In DMs the person the bot wrote to counts. `member_joined` and `member_left` are kept, but they do not wake an agent by themselves: they are held and included as `heldMemberEvents` on the next batch or the next push for that server.
>
> **Wake filtering.** A duplicate Discord delivery of a message that is already queued or was accepted by the agent webhook (HTTP 2xx) is not pushed again. When `INBOX_FILE` is set, those handled message IDs are saved next to the inbox as `delivered-message-ids.txt`. An edit is skipped only when the text and attachments are exactly the same as the last version this process forwarded (Discord embed unfurls and pins look like this). Any edit that changes the text or attachments, or whose previous version is unknown, is still pushed as `message_edited`. Short replies, thanks, `ok`, and emoji-only messages are still pushed.
>
> **Failure alert.** After 3 failed pushes in a row to one server's webhook, the bot DMs `WEBHOOK_ALERT_USER_ID` (at most once an hour per server).
>
> **Channel archive, search and catch-up.** Every server-channel message is recorded in `CHANNEL_ARCHIVE_FILE` (default next to `INBOX_FILE`); edits replace the stored text and deleted messages are removed. The DM log channels are left out. After a restart the gap is filled from Discord, and `backfill_channel_archive` loads earlier history. `catch_up` keeps one place per reader name in `read-state.txt`, and the journal lives in `journal.txt`, both next to `INBOX_FILE`.
>
> **Read size and format.** One `read_messages` or `get_updates_since` result is held under `READ_MAX_CHARS` characters (default 60000, `0` = no limit, or `maxChars` per call); what did not fit is named with the exact call that fetches it. `READ_SLIM=on` (or `slim=true` per call) shows files by name with the message ID instead of their links and shortens the bot's own posts, keeping its three latest on a page whole; the default is off.
>
> **Files.** `view_attachment` delivers a picture as MCP image content (`spring.ai.mcp.server.tool-response-mime-type.view_attachment=image/jpeg`). To attach a file from an agent's workspace: `curl -sT ./chart.png https://<bot>/files/chart.png` answers `upload:<id>`, which is accepted wherever `attachmentUrls` is; uploads are kept for `UPLOAD_TTL_MINUTES` (default 120) in `UPLOAD_DIR` (default next to `INBOX_FILE`), 8 MB each.
>
> **Tags, replies and reactions.** In `send_message`, `@Name`, `@Role` and `#channel` written as text become real mentions when exactly one member or role has that name (nickname, display name or username); `replyToMessageId` replies to a message and `silent=true` suppresses the notification (both also on `send_private_message`). `add_reaction` takes any emoji: the character, a common name (`thumbsup`, `eyes`), a custom emoji name or `<:name:id>`, several per call.
>
> **Typing indicator.** The bot shows typing when someone DMs it, mentions it or replies to it, until it posts or reacts there or `TYPING_MAX_SECONDS` (default 60) pass. `TYPING_INDICATOR=off` disables the automatic behavior.
>
> **DM archive and notes.** Every DM in and out is appended to `DM_ARCHIVE_FILE` and person notes are kept in `NOTES_FILE` (both default to files next to `INBOX_FILE`). Notes are scoped to a server or `all`; scoping is a convention for agents, not access control.
>
> **File storage.** `store_file` posts files to the server's channel whose name ends with `MEDIA_CHANNEL_SUFFIX` (default `announcer-media`) and returns a message link. A Discord message link is accepted anywhere `attachmentUrls` is, and attaches that message's files fresh, so stored files do not expire the way plain Discord file URLs do.
> To mirror every DM conversation into a per-server log channel (for managers to read without an agent), set `DM_LOG_CHANNELS` to comma-separated `guildId:channelId` pairs. Each DM, and each reply the bot sends, is posted to the log channel of every mapped server the member belongs to; someone in none of them goes to `DM_LOG_FALLBACK_CHANNEL_ID` if set. Times are shown in `DM_LOG_TIMEZONE` (default `Pacific/Honolulu`). Content is posted verbatim, so restrict those channels to management.
> Fields: `type`, `isRetry`, `guildId` (null for DMs), `routedGuildId`, `routedGuildName`, `memberGuildIds`, `channelId`, `channelName` (null for DMs), `messageId`, `messageIds`, `messageCount`, `userId`, `username`, `displayName`, `sender` (`name`, `nickname`, `roles` in the routed server), `receivedAt`, `receivedAtLocal`, `content`, `attachments`, and `recentMessages`: the 6 messages of that conversation before this push (oldest first, each with `from`, `fromUserId`, `isBot`, `at`, `atIso`, `text`, `attachments`), so an agent can usually reply without reading the thread.
> Read tools (`read_messages`, `read_private_messages`, `get_updates_since`, `check_dm_inbox`) return a compact one-line-per-message format by default (local time in `DISPLAY_TIMEZONE`, default `Pacific/Honolulu`; name; text with mentions resolved; attachment names), with the oldest and newest message IDs once per page. Pass `verbose=true` for per-message IDs, user IDs, usernames and mention legends.
> `send_message` and `send_private_message` accept `attachmentUrls` (comma-separated http(s) URLs, up to 10 files of 8 MB each); the bot downloads each file and attaches it to the message. Google Drive share links are converted to direct downloads.
> Every tool call is logged (`tool <name> <bytes> bytes <ms> ms`) and `get_tool_usage` returns per-tool totals since start (calls, bytes returned, average and max size, duration, errors), so agents can measure their real context cost.

#### Message Management
- [`send_message`](): Send a message to a specific channel
- [`edit_message`](): Edit a message from a specific channel
- [`delete_message`](): Delete a message from a specific channel
- [`get_updates_since`](): All new messages across channels since a time (`sinceMinutes` or `since`), grouped by server and channel; one call for a periodic sweep
- [`read_messages`](): Read message history from a specific channel (includes attachment metadata, supports `count` 1-100 and optional cursor: `before` or `after` or `around`)
- [`add_reaction`](): React to a message (server channel or DM) as a lightweight acknowledgement instead of a reply
- [`search_all`](): Search every channel message and every DM on record by words, person, place and date; `countBy` returns counts instead of messages
- [`catch_up`](): Only what is new for a named reader since it last looked (a channel, a DM or a whole server); the bot remembers each reader's place
- [`journal_add`](): Leave a short note of what was read or handled, attached to a channel, a DM or a server
- [`journal_read`](): Read those notes
- [`backfill_channel_archive`](): Copy older channel history from Discord into the archive
- [`view_attachment`](): Returns a posted picture as an image the model can look at (resized JPEG)
- [`read_attachment_text`](): Returns the contents of a posted text or CSV file
- [`get_reactions`](): Who reacted to a message, and with what
- [`list_pins`](): A channel's pinned messages
- [`forward_message`](): Forward a message, files included, to another channel or a DM
- [`list_threads`](): Active or closed threads of a channel or server
- [`manage_thread`](): Rename, close, reopen, lock a thread, add or remove people
- [`create_thread`](): Start a thread from a message or in a channel
- [`pin_message`](): Pin or unpin a message
- [`send_typing`](): Show the typing indicator while working on something long
- [`search_dms`](): Search the bot's permanent archive of every DM (both directions) by words, person and date
- [`backfill_dm_archive`](): Copy older DM conversations from Discord into the archive
- [`save_person_note`](): Save a lasting note about a person, scoped to a server or shared; notes ride along in pushes as `senderNotes`
- [`get_person_notes`](): Read the notes about a person
- [`delete_person_note`](): Delete a note by number
- [`send_bulk_private_message`](): DM up to 50 people (IDs and/or a role) in one call, with `{name}`/`{first}`, a dry run, and a delivery report
- [`find_member`](): Look up a person by ID or name and see their nickname and roles in each server
- [`list_role_members`](): Everyone who holds a role in a server
- [`get_push_stats`](): Pushes (agent wakes) and avoided wakes per server, channel and type per day
- [`list_servers`](): Live directory of every server, category and channel with IDs and watch/media/dm-log flags
- [`set_channel_watch`](): Add, change (`fast`/`batched`) or remove channels whose every message is pushed to the agent
- [`store_file`](): Save files to the server's private media channel and get a non-expiring link to reuse them
- [`remove_reaction`](): Remove a specified reaction (emoji) from a message

#### Buttons, Forms, Approvals and Polls
- [`send_buttons`](): Post a message with up to five buttons in a channel or DM; each press is recorded with who and when and sent to the agent as a `button_clicked` event. `once=true` closes it after the first press; `who` limits who may answer
- [`request_approval`](): Ask an approver (by DM, or any approver in a channel) to approve an exact draft with Approve and send / Edit then send / Deny. On approval the bot sends the text itself and the agent gets `approval_resolved`. The person asked by DM must be an approver
- [`send_form`](): A button that opens a short form (up to five fields); answers arrive as `form_submitted`
- [`get_responses`](): Who pressed what and when; with a role or a list of people, who has not answered yet
- [`send_poll`](), [`get_poll_results`](): Native Discord polls and their counts

#### Schedules and Follow-ups
- [`schedule_message`](): Send a message later or on a repeating schedule (daily, weekdays, weekends, or days such as mon,wed,fri) in a named timezone, with no agent run when it goes out
- [`remind_me`](): Wake the agent at a set time with a note (`reminder` event)
- [`await_reply`](): Wake the agent only if a person has not written back by a deadline (`no_reply` event)
- [`list_scheduled`](), [`cancel_scheduled`](): See and stop what is queued

> Jobs are kept in `schedule.txt` next to the inbox file and survive restarts. A one-time message more than an hour late (the bot was down) is not sent late: the agent gets `scheduled_missed` instead.

#### People
- [`set_roster`](): Record work identifiers for a Discord account (transporter ID, payroll name, position, station); SSNs, pay, bank details, addresses and phone numbers are refused
- [`find_person`](): Find a person by a work identifier or any part of a name
- [`person_brief`](): One person on one page: roles, roster fields, notes, recent activity and DM state
- [`send_bulk_private_message`](): now takes `rows` (`userId | key=value; key=value`) for per-person values, fills roster fields as placeholders, skips anyone with an unfilled placeholder, and returns a campaign ID
- [`campaign_status`](): For a bulk send: who replied, who has not, and optionally who reacted

#### Insights
- [`list_unanswered`](): Watched channels and DMs whose latest message is from a person, has sat for a while, and has no response or bot reaction
- [`daily_brief`](): One server's last day from the bot's own records: volume by channel and person, files, safety-keyword matches, joins and leaves, DMs, and what is still waiting

> **Safety notices.** A message that matches an urgent keyword (`WEBHOOK_URGENT_KEYWORDS`) wakes the agent and is also sent by DM straight to the people in `URGENT_NOTIFY_USER_IDS` (default: `WEBHOOK_ALERT_USER_ID`; `off` disables), at most once per channel or DM every ten minutes.

#### Files and PDFs
- [`view_attachment_sheet`](): All of a message's pictures, or a PDF's pages, as one numbered picture (up to 12 tiles); open any one at full size with `view_attachment`
- [`view_attachment`](): now also shows a PDF one page at a time (`page`)
- [`read_attachment_text`](): now also reads a PDF's text page by page (`pages`) and says when it looks scanned

#### Round 3 additions
- [`send_buttons`](): `userIds` sends one shared question to several people by DM; with `once=true` the first tap settles it and every other copy is closed automatically. `owner` (also on `send_form`, `request_approval`, `remind_me`, `await_reply`, `schedule_message`) is echoed in the event so the right agent picks it up when several share a server
- [`send_buttons`]() options for first-come questions: `slots` (how many people can take it before it closes), `showNames` (default off for `userIds`: the others are only told it has been filled; `closedText` sets that wording) and `dryRun` (with `userIds`: list the recipients and send nothing)
- [`schedule_message`](): monthly repeats: `monthly:15`, `monthly:last`, `monthly:1st-mon`, `monthly:last-tue`, `monthly:2nd-last-tue`
- [`catch_up`](): `excludeChannelIds` for a server-wide read
- [`get_tool_usage`](): kept per day on disk (`tool-usage.txt`), so restarts do not reset it; `days` picks the window
- `channel_digest` events now say `attention: respond` and list `needsHandling` when they hold posts from fast channels or ones that look addressed to the bot

#### DMs

How the bot treats DMs, for every agent together. The bot is the one place that sees every DM whoever sent it, so these rules need no agent to keep its own tally.

- **Typing hold.** A DM starts a short hold (45 seconds) so a thought sent in parts is one wake. The hold also waits while the person is still typing (Discord's "is typing" signal), about 15 seconds after each further message, and 40 seconds after a picture sent with no words, up to a cap counted from the first message (`typingHoldSeconds`, default 120, 0 = off, per server in `set_wake_options`). A safety keyword is never held, and takes the person's held messages with it. `get_push_stats` counts second wakes avoided as `held_typing`.
- **Closing thanks.** A DM that only says thanks or ok rides along on the server's next wake as a held message (marked `"dm": true`) instead of starting a wake, but only when it cannot be an answer: the bot's last DM to that person was a plain reply, the bot has not asked them anything or reached out to them in the last 12 hours, the message has no attachment, and no `await_reply` is waiting on them. `holdDmThanks=false` turns it off for a server.
- **Replies and contacts.** A DM from the bot is a reply when the person wrote in the last hour, or their latest message is still unanswered and under a day old. Anything else is the bot reaching out, counted as one contact per person (messages within two minutes of each other are one). `send_private_message`, `send_bulk_private_message` and `send_buttons` take `maxContacts` (skip anyone who has already had that many today, on the server's clock), `countsAsContact=false` (do not count this one) and `urgent=true` (send now, do not count). Send results and `person_brief` show the count. The count is one number per person across all servers; for someone in several servers, the quiet hours and the clock for the daily reset are those of the server that handles their DMs, unless the sender passes `guildId` (on `send_private_message`, `send_bulk_private_message` and `send_buttons`).
- **DM quiet hours.** `set_wake_options dmQuietHours=21:00-07:00` (off by default, in the server's timezone): an unprompted DM in those hours is held and sent when they end, as a scheduled job that `list_scheduled` shows and `cancel_scheduled` drops. Replies are never held; `urgent=true` sends at once. A message set up with `schedule_message` goes out at its time. A DM with buttons or a form cannot wait, so it is refused with the reason.
- **People who have left.** A roster `status` (or `employment_status`) of terminated, termed, resigned, separated, offboarded, former or DoNotContact, or `do_not_dm=yes`, blocks DMs to that person, in every server: the roster goes by Discord user ID. Bulk sends and shared buttons skip them and say so; a single DM needs `overrideBlock` with a reason.
- **Long messages.** `send_message`, `send_private_message` and `send_bulk_private_message` split a message over 2,000 characters at blank lines or line breaks (a cut code block is closed and reopened), up to 10 parts.
- **Reactions as answers.** In `list_unanswered` and `list_dm_conversations`, a reaction from the bot counts as the answer, in channels and DMs. The eyes emoji is the exception: it means seen and still open.
- **More in each DM wake.** `replyTo` (the message the person answered with Reply: who wrote it and how it starts) and `campaign` (`campaignId`, `sentAt`, `preview` of the bulk DM that person last received, within three days).

#### Slash-command Forms

- [`define_command`](): Create or change a slash command that opens a short form. A person types `/name` in the server or in their DM with the bot, fills in up to five fields, and the server's agent is woken with `form_submitted` (`command`, `formTitle`, `answers`, `attachments`, who sent it with roles and roster fields, `submittedIn`). Fields are one per line, `Label | hint | required/optional | kind`, where kind is `short`, `long`, `choice: A, B, C` or `file`. The person gets a receipt with their answers; in a DM it stays in the conversation. `dm=true` (default) also offers the command in DMs to that server's members; `adminOnly=true` shows it to server administrators only, for trying it out.
- [`list_commands`](): What is defined, and with `name` the latest submissions of one command
- [`delete_command`](): Remove a command

Nothing appears for anyone until an agent defines a command, and free-text messages keep working as before. A command is visible to the whole server as soon as it is defined, so tell the team first. The bot needs the `applications.commands` scope in the server (included when a bot is added with the `bot` scope); the tool says so plainly if it is missing.

#### Waking the Agent
- [`get_wake_options`](), [`set_wake_options`](): Per-server quiet hours, digest times, timezone and how much earlier conversation each wake carries
- [`test_webhook`](): Send a test wake to one server's agent and report whether its endpoint accepted it
- [`set_channel_watch`](): now also takes `digest`: the channel never wakes by itself; its messages go out in the server's digest

> **What every wake carries.** `wakeSeq` / `wakeId` (a per-server number that only goes up, so a gap means a missed wake), `attention` (`urgent`, `respond` or `fyi`) with `attentionReason` and `addressedToBot`, `recentMessages` (everything since the bot's own last post there, at least 6 messages, within the server's limits) with `contextComplete`, `journalNotes` (the latest journal notes for the server) and `senderRoster` (the sender's roster fields).
>
> **Delivery.** A push that fails with a network error, 5xx, 429 or 408 is retried after 5 seconds, then queued on disk (`wake-queue.txt`) and retried after 30 seconds, 2, 5, 10 and 15 minutes for up to an hour; a late delivery carries `isRetry:true` and `delayedSeconds`. After a restart the bot looks at what was posted while it was away, in channels and recently active DMs, and handles each message as if it had just arrived, with `deliveredLate:true`.
>
> **Digest and quiet hours.** Messages in a `digest` channel, and ordinary watched-channel messages during a server's quiet hours, are sent as one `channel_digest` event at the next digest time or when quiet hours end. DMs, @mentions, replies to the bot and urgent keywords always wake at once. Both are off until set.
>
> **No-action figures.** `get_push_stats` shows, per channel, how many message wakes led to no reply or reaction from the bot there within 10 minutes.

#### Channel Management
- [`create_text_channel`](): Create a new text channel
- [`edit_text_channel`](): Edit settings of a text channel (name, topic, nsfw, slowmode, category, position)
- [`delete_channel`](): Delete a channel
- [`find_channel`](): Find a channel type and ID using name and server ID
- [`list_channels`](): List of all channels
- [`get_channel_info`](): Get detailed information about a channel
- [`move_channel`](): Move a channel to another category and/or change its position

#### Category Management
- [`create_category`](): Create a new category for channels
- [`edit_category`](): Edit a category (rename or move position)
- [`delete_category`](): Delete a category
- [`find_category`](): Find a category ID using name and server ID
- [`list_channels_in_category`](): List of channels in a specific category

#### Webhook Management
- [`create_webhook`](): Create a new webhook on a specific channel
- [`delete_webhook`](): Delete a webhook
- [`list_webhooks`](): List of webhooks on a specific channel
- [`send_webhook_message`](): Send a message via webhook

#### Role Management
- [`list_roles`](): Get a list of all roles on the server with their details
- [`create_role`](): Create a new role on the server
- [`edit_role`](): Modify an existing role's settings
- [`delete_role`](): Permanently delete a role from the server
- [`assign_role`](): Assign a role to a user
- [`remove_role`](): Remove a role from a user

#### Moderation and User Management
- [`kick_member`](): Kicks a member from the server
- [`ban_member`](): Bans a user from the server
- [`unban_member`](): Removes a ban from a user
- [`timeout_member`](): Disables communication for a member for a specified duration
- [`remove_timeout`](): Removes a timeout (unmute) from a member before it expires
- [`set_nickname`](): Changes a member's nickname on the server
- [`get_bans`](): Returns a list of banned users on the server with ban reasons

#### Voice & Stage Channel Management
- [`create_voice_channel`](): Create a new voice channel in a guild
- [`create_stage_channel`](): Create a new stage channel for audio events
- [`edit_voice_channel`](): Edit settings of a voice or stage channel (name, bitrate, user limit, region)
- [`move_member`](): Move a member to another voice channel
- [`disconnect_member`](): Disconnect a member from their current voice channel
- [`modify_voice_state`](): Server mute or deafen a member in voice channels

#### Scheduled Events Management
- [`create_guild_scheduled_event`](): Schedule a new event on the server (voice, stage, or external)
- [`edit_guild_scheduled_event`](): Modify event details or change its status (start, complete, cancel)
- [`delete_guild_scheduled_event`](): Permanently delete a scheduled event
- [`list_guild_scheduled_events`](): List all active and scheduled events on the server
- [`get_guild_scheduled_event_users`](): Get list of users interested in a scheduled event

#### Channel Permission Overwrites
- [`list_channel_permission_overwrites`](): List all permission overwrites for a channel with role/member breakdown
- [`upsert_role_channel_permissions`](): Create or update permission overwrite for a role on a channel
- [`upsert_member_channel_permissions`](): Create or update permission overwrite for a member on a channel
- [`delete_channel_permission_overwrite`](): Delete a permission overwrite for a role or member from a channel

#### Invite Management
- [`create_invite`](): Create a new invite link for a specific channel
- [`list_invites`](): List all active invites on the server with their statistics
- [`delete_invite`](): Delete (revoke) an invite so the link stops working
- [`get_invite_details`](): Get details about a specific invite (works for any public invite)

#### Forum Management
- [`create_forum_channel`](): Create a new forum channel
- [`edit_forum_channel`](): Edit settings of a forum channel (name, topic, nsfw, slowmode, category, position, default sort, default layout)
- [`list_forum_channels`](): List all forum channels in the server
- [`get_forum_channel_info`](): Get detailed information about a forum channel including tags and settings
- [`list_forum_tags`](): List all available tags in a forum channel
- [`create_forum_post`](): Create a new forum post (thread) with an initial message in a forum channel
- [`list_forum_posts`](): List active posts (threads) in a forum channel
- [`modify_forum_post`](): Modify a forum post: lock/unlock, archive/unarchive, pin/unpin, or change applied tags

#### Emoji Management
- [`list_emojis`](): List all custom emojis on the server
- [`get_emoji_details`](): Get detailed information about a specific custom emoji
- [`create_emoji`](): Upload a new custom emoji to the server (base64 or image URL, max 256KB)
- [`edit_emoji`](): Edit an existing emoji's name or role restrictions
- [`delete_emoji`](): Permanently delete a custom emoji from the server

>If `DISCORD_GUILD_ID` is set, the `guildId` parameter becomes optional for all tools above.

<hr>

A more detailed examples can be found in the [Wiki](https://github.com/SaseQ/discord-mcp/wiki).

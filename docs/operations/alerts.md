# Alerts

This page tells you how HomeGAP sends you a message when something needs attention, and how to configure the channels.

## What an alert is

Each item under **Needs attention** in the dashboard is an alert. Examples are a node that is down, a service that fails and a certificate that HomeGAP cannot renew. HomeGAP sends one message when the item starts and one message when it ends.

HomeGAP has no second monitor for alerts. It sends what the dashboard shows, with these rules:

| Rule | What it does |
| --- | --- |
| Hold | An item sends a message only after it is open for `alerts.hold` (default 2 minutes). An item that ends before that sends nothing. |
| Cause | An item that a different item causes sends nothing while that item is open. If a node is down, you get one message for the node, and none for its services. If a service fails, you get none for the same failure that a trusted node sees from outside. The message gives the number of items that it covers. |
| Resolved | When an item ends, HomeGAP sends `Resolved` with the duration. Only an item that sent a message does this. |
| Group | Items that are ready at the same time go in one message. |
| Restart | HomeGAP keeps the open alerts in `alerts.json`. After a restart of the orchestrator, an open item does not send a second message. |

Without a channel in the config, HomeGAP sends nothing.

## Add a channel

A channel is an address that accepts a POST request (`webhook`), or a mail server (`smtp`). This example has one of each:

```yaml
alerts:
  hold: 2m
  channels:
    - name: ntfy
      type: webhook
      url: https://ntfy.example.net/homegap
      format: ntfy
    - name: mail
      type: smtp
      host: smtp.example.net
      port: 587
      username: homegap@example.net
      password_env: HOMEGAP_SMTP_PASSWORD
      from: HomeGAP <homegap@example.net>
      to: [you@example.net]
```

1. Add the channel to `alerts.channels` in the config.
2. Put each secret of the channel in `.env`, for example `HOMEGAP_SMTP_PASSWORD`.
3. Give the orchestrator the new variable:

    ```bash
    docker compose up -d orchestrator
    ```

4. Send a test message:

    ```bash
    docker compose exec orchestrator homegap alerts test
    ```

    The command prints `sent` or the error for each channel.

HomeGAP reads the config again in each pass. A change of a channel that adds no variable needs only steps 1 and 4.

### Webhook

| Key | What it does |
| --- | --- |
| `url` | The address. It must start with `https://`. `http://` is only for a private address or a name without a dot, for example a container on the same network. |
| `url_env`, `url_file` | An environment variable or a file that has the address. Use one of them if the address has a token. |
| `format` | The body of the request. See the next table. The default is `homegap`. |
| `headers` | More headers for the request. |
| `headers_env` | Headers whose value is in an environment variable, for example `Authorization: NTFY_AUTH`. |

HomeGAP sends a POST request and waits 10 seconds for the answer. An answer with a 2xx status is a success.

| `format` | Service | Body |
| --- | --- | --- |
| `homegap` | Your own receiver | A JSON object with each field of the alert. |
| `ntfy` | ntfy | The text. The headers `Title`, `Priority`, `Tags` and `Click` have the other fields. |
| `discord` | A Discord webhook | `{"content": ...}` |
| `slack` | Slack, and services that accept its format | `{"text": ...}` |
| `gotify` | Gotify | `{"title": ..., "message": ..., "priority": ...}` |

This is the `homegap` format for one alert:

```json
{
  "version": 1,
  "status": "firing",
  "severity": "critical",
  "kind": "node.down",
  "key": "node:na1:down",
  "title": "Node na1 is down",
  "text": "...",
  "since": "2026-11-17T04:30:45Z",
  "resolvedAt": null,
  "sender": "homelab",
  "url": "https://orc.example.net/#nodes/na1",
  "covers": 8,
  "repeat": false
}
```

| Field | Value |
| --- | --- |
| `status` | `firing` or `resolved`. |
| `severity` | `warning` or `critical`. |
| `sender` | `homelab`, or the id of a trusted node. |
| `url` | The page of the dashboard for the item. It is `null` without `dashboard.hostname`. |
| `covers` | The number of open items that this item causes. |
| `repeat` | `true` for a message that `alerts.repeat` sends for an item that is still open. |

A message with two or more alerts is `{"version": 1, "alerts": [...]}`.

### Mail

| Key | What it does |
| --- | --- |
| `host`, `port` | The mail server. The default port is 587. |
| `security` | `starttls` (default), `tls` for a server that starts with TLS (port 465), or `none`. |
| `username` | The login. Without it, HomeGAP sends without a login. |
| `password_env`, `password_file` | The password. A channel with `username` needs one of them. |
| `from` | The sender, for example `HomeGAP <homegap@example.net>`. |
| `to` | The list of receivers. |

The mail is plain text, and its subject starts with `[HomeGAP]`. The mail for `Resolved` is a reply to the first mail of the alert, so a mail program shows the two together.

### Filter the alerts of a channel

```yaml
    - name: mail
      type: smtp
      # ...
      min_severity: critical
      send_resolved: false
      only: ["node.*", "homelab.*", "certificates.*"]
      except: ["label.*"]
```

| Key | Default | What it does |
| --- | --- | --- |
| `min_severity` | `warning` | The lowest severity that the channel gets: `warning` or `critical`. |
| `send_resolved` | `true` | With `false`, the channel gets no message when an alert ends. |
| `only` | Each kind | The kinds of alerts that the channel gets. |
| `except` | None | The kinds of alerts that the channel does not get. |

The kind of an alert is the first and the last part of its key. The key `node:na1:down` has the kind `node.down`. A `*` at the end of a pattern matches each kind that starts with the text before it.

## When the homelab is away

The homelab cannot send a message about its own outage. A [trusted node](trusted-node.md) does.

The homelab gives the trusted node each channel with its secrets. No node gets them. The homelab also sends the trusted node its state every 15 seconds. If no state arrives for 45 seconds, the homelab is away for the trusted node. After the hold, the trusted node sends `The homelab of <domain> does not answer`.

The trusted node has a link to each node, so the message tells you more:

| The trusted node reaches | The message says |
| --- | --- |
| One node or more | The homelab answers through no node. The home connection or the machine is down. |
| No node | The connection of the trusted node itself can be the cause. |

During the outage, the trusted node also sends a message for each node that does not answer it. When the homelab answers again, the trusted node sends `Resolved`.

If the homelab runs without an internet connection, its own messages wait. HomeGAP sends them when the connection is back.

Without a trusted node, HomeGAP sends no message about an outage of the homelab. In the other direction, the homelab sends a message when the trusted node does not answer.

## Mute the alerts

Mute the alerts before work that causes them, for example an upgrade of the homelab.

1. Start the mute:

    ```bash
    docker compose exec orchestrator homegap alerts mute 30m
    ```

2. Wait one minute. The trusted node gets the mute in the next pass.
3. Do the work.
4. End the mute:

    ```bash
    docker compose exec orchestrator homegap alerts mute off
    ```

During the mute, HomeGAP sends nothing. After the mute, HomeGAP sends each alert that is still open, and `Resolved` for each alert that ended. The longest mute is one day.

## When a channel fails

HomeGAP sends a failed message again after 1, 5, 15 and 60 minutes, and then every hour. After one day, it deletes the message. Each attempt is in the activity log, in the `alerts` domain, with its result.

After three failures in a row, the channel is an alert itself. That alert goes to the other channels, so use two channels of different types.

If an alert ends while its first message still waits, HomeGAP sends neither message.

## Show the alerts

```bash
docker compose exec orchestrator homegap alerts
```

The command prints each channel with its last result, the mute and the open alerts. `GET /api/alerts` returns the same data and the last 100 attempts. For a channel, they show only the host. They never show the address of a webhook or a password.

## The content of a message

A message has the names of your nodes and your services. It has no token, no key and no address of a visitor. The link in a message goes to your dashboard.

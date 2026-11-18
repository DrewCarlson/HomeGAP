# Alerts

This page tells you how HomeGAP tells you that something needs attention, and how to set up the channels.

## What an alert is

Each item under **Needs attention** in the dashboard is an alert: a node that is down, a service that fails, a certificate that HomeGAP cannot renew, a label with an error. HomeGAP sends one message when the item starts and one when it ends.

HomeGAP has no second monitor for this. What the dashboard shows is what it sends.

- **Hold.** An item sends a message only after it stayed open for `alerts.hold` (default 2 minutes). An item that ends before that sends nothing. A restart of a container causes no message.
- **Cause.** An item that follows from a different item sends nothing while that item is open. When a node is down, you get one message for the node, and not one for each service on it. The message says how many items it covers.
- **Resolved.** When the item ends, HomeGAP sends `Resolved` with the duration. Only an item that sent a message does this.
- **One message.** Items that are ready at the same time go in one message.
- **Restart.** HomeGAP keeps what it sent in `alerts.json`. After a start of the orchestrator, an open item does not send again.

With no channel in the config, HomeGAP sends nothing.

## Add a channel

A channel is an address that takes a POST request (`webhook`), or a mail server (`smtp`). Add the channels to the config:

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

1. Add the channel to `alerts.channels`.
2. Put each secret in `.env`, for example `HOMEGAP_SMTP_PASSWORD=...`. Then start the orchestrator again, so it has the new variable.
3. Send a test message:

    ```bash
    docker compose exec orchestrator homegap alerts test
    ```

    The command prints `sent` or the error for each channel.

HomeGAP reads the config again in each pass, so a change of a channel needs no restart. Only a new variable in `.env` needs one.

### Webhook

| Key | What it does |
| --- | --- |
| `url` | The address. It must start with `https://`. `http://` works only for a private address or a name with no dot, for example a container next to HomeGAP. |
| `url_env`, `url_file` | The address from an environment variable or a file. Use it for an address with a token in it. |
| `format` | The body that the service expects. See the table below. The default is `homegap`. |
| `headers` | More headers of the request. |
| `headers_env` | Headers with a value from an environment variable, for example `Authorization: NTFY_AUTH`. |

HomeGAP sends a POST request and waits 10 seconds for the answer. Each answer with a 2xx status is a success.

| `format` | For | What HomeGAP sends |
| --- | --- | --- |
| `homegap` | Your own receiver | A JSON object with all fields of the alert. |
| `ntfy` | ntfy | The text, with the headers `Title`, `Priority`, `Tags` and `Click`. |
| `discord` | A Discord webhook | `{"content": ...}` |
| `slack` | Slack and services that take its format | `{"text": ...}` |
| `gotify` | Gotify | `{"title": ..., "message": ..., "priority": ...}` |

The `homegap` format for one alert:

```json
{
  "version": 1,
  "status": "firing",
  "severity": "critical",
  "kind": "node.down",
  "key": "node:in-mumbai:down",
  "title": "Node in-mumbai is down",
  "text": "...",
  "since": "2026-11-17T04:30:45Z",
  "resolvedAt": null,
  "sender": "homelab",
  "url": "https://orc.example.net/#nodes/in-mumbai",
  "covers": 8,
  "repeat": false
}
```

`status` is `firing` or `resolved`. `sender` is `homelab`, or the id of a trusted node. `url` is the page of the dashboard, if `dashboard.hostname` is set. A message with more than one alert is `{"version": 1, "alerts": [...]}`.

### Mail

| Key | What it does |
| --- | --- |
| `host`, `port` | The mail server. The default port is 587. |
| `security` | `starttls` (default), `tls` for TLS from the first byte (port 465), or `none`. |
| `username` | The login. Without it, HomeGAP sends with no login. |
| `password_env`, `password_file` | The password. `username` needs one of them. |
| `from` | The sender, for example `HomeGAP <homegap@example.net>`. |
| `to` | The receivers. |

The mail is plain text. The subject starts with `[HomeGAP]`. The mail of a `Resolved` is an answer to the mail of its start, so a mail program shows the two together.

### Select what a channel gets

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
| `min_severity` | `warning` | The channel gets each alert from this level up: `warning` or `critical`. |
| `send_resolved` | `true` | With `false`, the channel gets no message when an alert ends. |
| `only` | All kinds | The kinds of alerts that the channel gets. |
| `except` | None | The kinds that the channel does not get. |

The kind of an alert is its key with no names in it: `node:in-mumbai:down` has the kind `node.down`. A `*` at the end matches each kind with that start. The `homegap` format has the kind in `kind`.

## When the homelab is away

The homelab cannot tell you that it is down. A [trusted node](trusted-node.md) does.

- The homelab gives the trusted node the channels with their secrets. No node gets them.
- The homelab sends the trusted node its state four times a minute. When nothing arrives for 45 seconds and the hold ends, the trusted node sends `The homelab of <domain> does not answer`.
- The trusted node has a link to each node, so the message says more than "down". If it reaches the nodes and the homelab answers through none of them, the home connection or the machine is down. If it reaches no node, its own connection can be the cause, and the message says so.
- While the homelab is away, the trusted node also tells you about a node that does not answer it.
- When the homelab answers again, the trusted node sends `Resolved`.

When the home connection is back, the homelab sends its own messages about the outage. They waited in its queue.

Without a trusted node, HomeGAP sends no message about an outage of the homelab. In the other direction, the homelab tells you when the trusted node does not answer.

## Mute the alerts

Mute the alerts before you do work that causes them, for example an upgrade of the homelab:

```bash
docker compose exec orchestrator homegap alerts mute 30m
```

- While the mute runs, HomeGAP sends nothing. After it, HomeGAP sends each alert that is still open, and `Resolved` for each one that ended.
- The trusted node gets the mute in the next pass. Wait one minute before you stop the homelab.
- `homegap alerts mute off` ends the mute. The longest mute is one day.

## If a message does not go out

HomeGAP tries again after 1, 5, 15 and 60 minutes, and then each hour. After one day, it drops the message. Each try is in the activity log, in the `alerts` domain.

After three failures in a row, the channel itself is an alert, which goes to the other channels. Add a second channel of a different type so that you hear about it.

A `Resolved` whose start still waits in the queue takes that start away. You get neither.

## See the alerts

```bash
docker compose exec orchestrator homegap alerts
```

The command prints each channel with its last result, the mute and the open alerts. `GET /api/alerts` returns the same, with the last 100 messages. Neither shows the address of a webhook or a password. They show only the host.

## What a message holds

A message names your nodes and your services. It holds no token, no key and no address of a visitor. The link in it goes to your dashboard, which has its own sign-in.

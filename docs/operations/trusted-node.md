# Trusted node

This page tells you what a trusted node is, how to add one, and how to keep it up to date.

## What a trusted node is

A trusted node is a second machine outside your home that HomeGAP trusts more than a node. It has no public name, and it opens no port. It stands in for the homelab while the homelab is away.

| | Homelab | Trusted node | Node |
| --- | --- | --- | --- |
| Where | At home | A VPS, or a machine at a second place or at a friend's | A VPS |
| Public DNS name | No | No | Yes |
| Open ports | None | None | Yes |
| Takes traffic from the internet | No | No. Only from the nodes, over the mesh. | Yes |
| Certificate for a passthrough name | Yes | Yes, its own | No |
| Reads the traffic of a passthrough name | Yes | Only while it stands in | No |
| Count | 1 | 0 or 1 | 1 or more |

Everything works with no trusted node. It is an option.

## What it does

Without a trusted node, a passthrough name gives a connection error while the homelab is away. The node holds no certificate for the name, so it cannot show a page.

With a trusted node:

1. The node still forwards the encrypted stream. It still holds no certificate for the name.
2. The maintenance service of the node sees that the homelab does not answer and that the trusted node answers. It sends the passthrough names to the trusted node, over the mesh.
3. The trusted node ends TLS with its own certificate. It answers with the "back shortly" page and status 503, for each name.
4. The homelab answers again, and the node sends the names to the homelab again.

| The node reaches | A passthrough name goes to | A name that the node terminates |
| --- | --- | --- |
| The homelab | The homelab | The homelab |
| Not the homelab, but the trusted node | The trusted node, which shows the page | The page of the node |
| Neither | Nowhere. The node closes the connection. | The page of the node |

A trusted node does not make your services available during an outage. It makes the outage visible, with a valid certificate.

A trusted node also tells you that the homelab is away, through your alert channels. See [Alerts](alerts.md#when-the-homelab-is-away).

## Before you add one

- Select a machine at a place with a different internet connection and a different power supply than your home.
- The machine needs Docker with the Compose plugin, WireGuard in its kernel, and outgoing UDP and HTTPS. It needs no port forward and no public address. A small VPS is sufficient.
- The machine holds the key of a certificate for your passthrough names. A person with root on the machine can use that key if that person also controls a node. Use a machine of a person that you trust.
- The homelab needs a public name for the join. See [The name of the join](#the-name-of-the-join).

## Add the machine of a friend

Your friend gives you no SSH access. Your friend runs one command.

1. On the **Nodes** page, type a name for the trusted node, for example `guard`. Click **Invite a machine**. Or run this command in the orchestrator container:

    ```bash
    homegap trusted-node invite guard
    ```

    HomeGAP adds the node to `trusted_nodes` in the config and shows one line:

    ```bash
    curl -fsSL https://vpn-join.example.net/<token>/install.sh | sh
    ```

2. Send the line to your friend. It is valid for 24 hours and for one machine.
3. Your friend runs the line on the machine. The script writes the folder `~/homegap-trusted`, starts two containers and prints a check code of six words. See [Host a trusted node](trusted-node-host.md), the page for your friend.
4. Make sure that the **Nodes** page shows `a machine asks to join`, with the address of the machine and a check code.
5. Compare the check code with the code that your friend reads to you.
6. Click **Accept**. Or run `homegap trusted-node accept guard`.

Nothing reaches the machine before you accept it. After that, the machine joins the mesh, and HomeGAP orders its certificate. The **Nodes** page shows `answers` and the certificate as `installed`.

To refuse the machine, click **Decline**. Then make a new invite for another machine.

### The token of the invite

- The token is a part of the address. It permits the download of the files of the node, and it is the secret of the join.
- An address with a token that is wrong, used or too old answers 404, for the script and for each file.
- Before the join, the machine can download the files more than once. A run that failed can start again.
- The token ends when the join request arrives, or after 24 hours. From then on, no other machine can use it. The machine that asked can ask again with the same keys until you accept or decline it.

### The check code

The machine makes its keys itself. The check code is six words that the script computes from those keys. The dashboard computes the same words from the keys that arrived. Equal words tell you that the request comes from the machine of your friend, and not from a line that another person got.

### The name of the join

The script, its files and the join request go to the sign-in container of the homelab. The address depends on your front door:

| Front door | The address of the join | Who can read the join |
| --- | --- | --- |
| A wildcard front door in passthrough mode | `https://vpn-join.<domain>` | The homelab only. The nodes pass the name through, and your Traefik ends TLS. |
| Each other case | The address of the sign-in, with `/join` | A node, because the node ends TLS for the sign-in. |

`sign_in.join_host` sets a different name. With a name of its own, your Traefik needs two things:

- The HTTP provider of the orchestrator (`providers.http.endpoint`), which gives Traefik the route of the join. See [Install on the homelab](../getting-started/install.md).
- A certificate for the name. A wildcard certificate for the domain covers it.

When a node can read the join, the invite says so. Then compare the check code before you accept.

## Add your own machine over SSH

For a machine that you control, HomeGAP does the same join over SSH.

1. Add the machine to the config, with its SSH address and a key that logs in as root or as a user with `sudo`:

    ```yaml
    trusted_nodes:
      - id: guard
        host: 203.0.113.50
        ssh_key_file: /data/ssh/guard
    ```

2. Wait for the next pass. HomeGAP installs Docker if the machine has none, makes an invite, and runs its command on the machine. The folder of the stack is `/opt/homegap-trusted`, and the machine gets the update service.
3. Make sure that the **Nodes** page shows `answers`.

HomeGAP reads the check code on the machine over SSH. It accepts the request with that code itself, so you get no question. If another machine uses the invite first, the request waits for you.

SSH is only for this setup. After the join, the homelab reaches the trusted node through the mesh.

## Updates

The stack on the machine has no Docker socket, so it cannot replace itself. When the homelab runs a new version, the agent of the trusted node writes the file `update/request` in the folder of the stack. The script `update.sh` in that folder does the update:

1. It reads the request. It accepts only the images of the stack, each from the repository that the install wrote down. It never runs a text of the file.
2. It starts the stack with the new images and waits until the agent runs.
3. It removes the images that the stack ran before, and no other image.
4. If the new stack does not start, it starts the old one again.

| The machine has | What happens |
| --- | --- |
| The update service | systemd watches the request file and runs `update.sh` once after a change. No process stays, and nothing polls. |
| No update service | The **Nodes** page shows `out of date`, and the dashboard has an item for it. The owner of the machine runs `~/homegap-trusted/update.sh`. |

The install script asks if it can add the update service. The service is two systemd units: `homegap-trusted-update.path` and `homegap-trusted-update.service`. A machine with no systemd has no update service.

A change of the config or of your services needs no update. The agent gets it from the homelab.

## The certificate

HomeGAP orders a second certificate for the trusted node, with the DNS challenge. It holds each passthrough name, and the wildcard of a front door that takes each name under its domain.

- The trusted node makes the key and a request. The homelab orders with that request. The key is never on the homelab, on a node or in a backup.
- HomeGAP orders again when the names change and when one third of the lifetime remains. If the homelab is away for weeks, the certificate can end.
- When you remove the trusted node, HomeGAP revokes its certificate.

## Remove a trusted node

1. Click **Remove** on the **Nodes** page. Or run `homegap trusted-node remove guard`. HomeGAP removes the node from the config, forgets its keys and revokes its certificate. The nodes drop it from the mesh on the next pass.
2. On the machine, run the script of the stack:

    ```bash
    ~/homegap-trusted/remove.sh
    ```

    The script stops the stack and removes its images, the update service and the folder.

## Check a trusted node

| What you see | What it means | What to do |
| --- | --- | --- |
| `a machine asks to join` | A machine used the invite and waits for you. | Compare the check code, then accept or decline. |
| `no answer` | The homelab gets no answer through the tunnel. | Make sure that the machine runs and has outgoing UDP. On the machine, read `docker compose logs homegap-agent` in the folder of the stack. |
| `out of date` | The stack runs other images than the homelab. | Wait for the update service, or run `update.sh` on the machine. |
| Certificate `order failed` | The homelab cannot order the certificate. | Read the entry in the activity log. HomeGAP tries again after one hour. |

The list is also available on the command line:

```bash
homegap trusted-node list
```

## The sign-in during an outage

Without a trusted node, each node ends TLS for the name of the sign-in. A person with root on a node can then read the session tokens of the devices that connect through it. During an outage of the homelab, each node signs devices in itself.

A trusted node can take both parts from the nodes. The setting `sign_in.stand_in` selects who has them:

| Value | While the homelab is away | The name of the sign-in on a node |
| --- | --- | --- |
| `auto` (default) | The trusted node, if one can. Each node in each other case. | As `trusted` or as `edges`. |
| `trusted` | The trusted node signs devices in, for the exits of the nodes. | The node passes the name through and reads nothing. |
| `edges` | Each node signs devices in for its own exit. | The node ends TLS. |
| `none` | Nobody signs a device in. A connected device keeps its tunnel. | The node passes the name through if it can. |

The trusted node takes the sign-in only if these three things are true:

- A trusted node joined and serves its certificate.
- A wildcard front door in passthrough mode covers the name of the sign-in.
- Your Traefik reads its routes from the orchestrator (the HTTP provider). The orchestrator gives it the route of the sign-in.

With `auto`, HomeGAP changes nothing while one of them is not true. With `trusted`, the activity log says which one is missing.

What changes for you when the trusted node takes the sign-in:

- **The certificate of the sign-in.** Your Traefik ends TLS for the name of the sign-in, so it needs a certificate for that name. A wildcard certificate for the domain covers it. The certificate of the nodes loses the name, and HomeGAP orders it again one time.
- **During an outage.** The node sends the name of the sign-in to the trusted node, as it does each passthrough name. The trusted node signs a device in and sends its WireGuard key to the exit of each node. As with a node, the device gets the exits only, and a HomeGAP password is the only way to sign in.
- **If the trusted node is away too.** Nobody signs a device in. HomeGAP does not give the sign-in back to the nodes for that time, because that puts the tokens back on the nodes.
- **The node of a device.** A node that passes the name through cannot tell the sign-in its id. The homelab reads the node from the tunnel of the device, after the first packet. The device then gets the public names of that node a moment later.

The **Nodes** page shows nothing new for this. The activity log has an entry in the `sign-in` domain after each change, and the status (`GET /api/status`) has the mode in `signInMode`.

## The status page during an outage

With `status_page.enabled`, a node shows its "back shortly" page for the status page while the homelab is away. That page says nothing about the outage.

With a trusted node, the node sends the names of the status page to the trusted node, over the mesh. The node still ends TLS for those names. The page of the trusted node says:

- since when the homelab is away,
- which nodes answer the trusted node,
- the time of the last word of the homelab.

The page is plain HTML with no script, and it loads again each 30 seconds. Its status is 503 while the homelab is away.

## Checks from outside

The homelab cannot open its own public names as a visitor does, because it is behind its own front. The trusted node can. Once in a minute, it opens each public name through each node: it connects to the public address of the node with the name, and reads the status of the answer.

- A check fails if the connection or TLS fails, or if the status is 500 or more. A name that asks for a sign-in works.
- The **Nodes** page shows how many names answer from outside.
- A name that fails is an item under **Needs attention**, and so an alert. If no name answers through a node, there is one item for that node.
- A private name and a wildcard are not in the checks.

## Limits

- This version takes one trusted node.
- The trusted node is one more machine to keep. It needs little: outgoing network, some CPU and some disk.
- With all nodes down, the homelab and the trusted node cannot reach each other. Then nobody reaches your names.
- If the trusted node and the homelab are away at the same time, a passthrough name gives a connection error, as with no trusted node.

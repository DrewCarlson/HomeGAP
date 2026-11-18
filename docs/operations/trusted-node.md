# Trusted node

This page tells you what a trusted node is, how to add one, and how to keep it current.

## What a trusted node is

A trusted node is a second machine outside your home that HomeGAP trusts more than a node. It has no public name, and it opens no port. It answers in the place of the homelab while the homelab is away.

| | Homelab | Trusted node | Node |
| --- | --- | --- | --- |
| Where | At home | A VPS, or a machine at a second location | A VPS |
| Public DNS name | No | No | Yes |
| Open ports | None | None | Yes |
| Takes traffic from the internet | No | No. Only from the nodes, over the mesh. | Yes |
| Certificate for a passthrough name | Yes | Yes, its own | No |
| Reads the traffic of a passthrough name | Yes | Only while the homelab is away | No |
| Count | 1 | 0 or 1 | 1 or more |

A trusted node is optional. HomeGAP works without one.

## What it does

A node holds no certificate for a passthrough name. Without a trusted node, it closes the connection for such a name while the homelab is away, and the visitor gets a connection error.

With a trusted node, the visitor gets the "back shortly" page with a valid certificate:

1. The maintenance service of the node finds that the homelab does not answer and that the trusted node answers.
2. The node sends each passthrough name to the trusted node, over the mesh. The stream stays encrypted, so the node reads nothing.
3. The trusted node ends TLS with its own certificate and answers with the page and status 503.
4. When the homelab answers again, the node sends the names to the homelab.

| The node reaches | A passthrough name goes to | A name that the node terminates |
| --- | --- | --- |
| The homelab | The homelab | The homelab |
| The trusted node, and not the homelab | The trusted node, which shows the page | The page of the node |
| Neither | Nowhere. The node closes the connection. | The page of the node |

Your services are not available during an outage. The trusted node changes what a visitor sees, and it does four more things:

- It tells you that the homelab is away, through your alert channels. See [Alerts](alerts.md#when-the-homelab-is-away).
- It can sign devices in during an outage. See [The sign-in during an outage](#the-sign-in-during-an-outage).
- It serves the status page during an outage. See [The status page during an outage](#the-status-page-during-an-outage).
- It checks your public names from outside. See [Checks from outside](#checks-from-outside).

## Requirements

- Docker with the Compose plugin.
- A Linux kernel with WireGuard (Linux 5.6 or later).
- Outgoing UDP and HTTPS. The machine needs no port forward and no public address.
- A location with a different internet connection and a different power supply than your home.
- A public name for the join on the homelab. See [The name of the join](#the-name-of-the-join).

!!! danger "Warning"
    The trusted node holds the key of a certificate for your passthrough names. A person with root on the machine, who also controls a node, can read the traffic of those names. Use a machine of a person that you trust.

## Add a machine with an invite

Use an invite for a machine that you cannot reach with SSH, for example the machine of a friend. Your friend runs one command.

1. Open the **Nodes** page.
2. Type a name for the trusted node, for example `guard`.
3. Click **Invite a machine**. HomeGAP adds the node to `trusted_nodes` in the config and shows one line:

    ```bash
    curl -fsSL https://vpn-join.example.net/<token>/install.sh | sh
    ```

4. Send the line to your friend. It is valid for 24 hours and for one machine.
5. Wait until your friend runs the line. The script prints a check code of six words. See [Host a trusted node](trusted-node-host.md), the page for your friend.
6. Make sure that the **Nodes** page shows `a machine asks to join`, with the address of the machine and a check code.
7. Compare the check code with the code that your friend reads to you.
8. Click **Accept**.

The machine gets nothing before you accept it. After that, it joins the mesh, and HomeGAP orders its certificate. The **Nodes** page then shows `answers`, and the certificate as `installed`.

To refuse the machine, click **Decline**. The invite ends, and a different machine needs a new invite.

The commands are `homegap trusted-node invite guard` and `homegap trusted-node accept guard`. See [Command line](../reference/cli.md#trusted-node).

### The token of the invite

The token is a part of the address. With it, a machine can download the files of the node and ask to join.

- An address with a token that is wrong, used or older than 24 hours answers 404, for the script and for each file.
- Before the join request, the machine can download the files more than once. A run that failed can start again.
- The token ends when the join request arrives. After that, no other machine can use it.
- The machine that asked can ask again with the same keys, until you accept or decline it.

### The check code

The machine makes its own keys. The script computes the check code from those keys, and the dashboard computes it from the keys that arrived. Equal codes tell you that the request comes from the machine of your friend.

### The name of the join

The script, its files and the join request go to the sign-in container of the homelab. The address depends on your front door:

| Front door | The address of the join | Who can read the join |
| --- | --- | --- |
| A wildcard front door in passthrough mode | `https://vpn-join.<domain>` | The homelab only. The nodes pass the name through, and your Traefik ends TLS. |
| Each other front door | The address of the sign-in, with `/join` | A node, because the node ends TLS for the sign-in. |

`sign_in.join_host` sets a different name. For a name of its own, your Traefik needs two things:

- The HTTP provider of the orchestrator, which gives Traefik the route of the join. See [Install on the homelab](../getting-started/install.md#the-http-provider).
- A certificate for the name. A wildcard certificate for the domain covers it.

If a node can read the join, the invite says so. In that case, the check code is your only proof of the machine.

## Add your own machine over SSH

For a machine that you control, HomeGAP does the join itself.

1. Add the machine to the config, with its SSH address and its SSH key:

    ```yaml
    trusted_nodes:
      - id: guard
        host: 203.0.113.50
        ssh_key_file: /data/ssh/guard
    ```

2. Wait for the next pass. HomeGAP installs Docker if the machine has none. Then it makes an invite and runs the command of the invite on the machine.
3. Make sure that the **Nodes** page shows `answers`.

The SSH user must be root, or a user with `sudo` and no password. The folder of the stack is `/opt/homegap-trusted`. On a machine with systemd, HomeGAP installs the update service.

HomeGAP reads the check code on the machine over SSH, and it accepts the request with that code. You get no question. If a different machine uses the invite first, that request waits for your answer.

HomeGAP uses SSH only for this setup. After the join, the homelab reaches the trusted node through the mesh.

## Updates

The stack on the machine has no Docker socket, so it cannot replace its own containers. When the homelab runs a different version, the agent of the trusted node writes the file `update/request` in the folder of the stack. The script `update.sh` in that folder does the update:

1. It reads the request. It accepts only the images of the stack, each from the repository in the file `repositories`. It runs no text from the request.
2. It starts the stack with the new images and waits for the agent.
3. It removes the images of the old version, and no other image.
4. If the new stack does not start, it starts the old version again.

| The machine has | What happens |
| --- | --- |
| The update service | systemd watches the request file and runs `update.sh` one time after each change. No process runs between two updates. |
| No update service | The **Nodes** page shows `out of date`, and **Needs attention** has an item. The owner of the machine runs `update.sh`. |

The update service is two systemd units, `homegap-trusted-update.path` and `homegap-trusted-update.service`. The install script asks before it adds them. A machine without systemd has no update service.

A change of the config or of your services needs no update. The agent gets it from the homelab.

## The certificate

HomeGAP orders a certificate for the trusted node with the DNS challenge. The certificate has each passthrough name, and the wildcard of a wildcard front door.

- The trusted node makes the key and a signing request, and the homelab orders with that request. The homelab never has the key.
- HomeGAP orders again when the names change, and when one third of the lifetime remains.
- If the homelab is away for longer than the remaining lifetime, the certificate expires.
- When you remove the trusted node, HomeGAP revokes the certificate.

## Remove a trusted node

1. Click **Remove** on the **Nodes** page. HomeGAP removes the node from the config, deletes its keys and revokes its certificate. On the next pass, the nodes remove it from the mesh.
2. On the machine, run the script in the folder of the stack:

    ```bash
    ~/homegap-trusted/remove.sh
    ```

    The script stops the stack. Then it removes the images, the update service and the folder.

On a machine that HomeGAP prepared over SSH, the script is `/opt/homegap-trusted/remove.sh`.

The command for step 1 is `homegap trusted-node remove guard`.

## The state of a trusted node

The **Nodes** page shows the state. `homegap trusted-node list` prints the same.

| State | Meaning | What to do |
| --- | --- | --- |
| `a machine asks to join` | A machine used the invite. | Compare the check code. Then accept or decline. |
| `answers` | The homelab reaches the trusted node through the tunnel. | Nothing. |
| `no answer` | The homelab gets no answer through the tunnel. | Make sure that the machine runs and has outgoing UDP. Read the log of the `homegap-agent` service on the machine. |
| `out of date` | The stack runs different images than the homelab asks for. | Wait for the update service, or run `update.sh` on the machine. |
| Certificate `order failed` | The homelab cannot order the certificate. | Read the entry in the activity log. HomeGAP tries again after one hour. |

## The sign-in during an outage

Without a trusted node, each node ends TLS for the name of the sign-in, and it signs devices in during an outage. A person with root on a node can then read the session tokens of the devices that connect through it.

A trusted node can take both jobs from the nodes. `sign_in.stand_in` selects who has them:

| Value | Who signs devices in during an outage | The name of the sign-in on a node |
| --- | --- | --- |
| `auto` (default) | The trusted node if it can, and each node if not. | As `trusted`, or as `edges`. |
| `trusted` | The trusted node, for the exit of each node. | The node passes the name through and reads nothing. |
| `edges` | Each node, for its own exit. | The node ends TLS. |
| `none` | Nobody. A connected device keeps its tunnel. | The node passes the name through if it can. |

The trusted node takes the sign-in only when these three conditions are true:

- A trusted node joined, and it serves its certificate.
- A wildcard front door in passthrough mode covers the name of the sign-in.
- Your Traefik reads its routes from the orchestrator. See [Install on the homelab](../getting-started/install.md#the-http-provider).

With `auto`, HomeGAP changes nothing until all three are true.

With `trusted`, a trusted node that joined signs devices in during an outage also when the second or the third condition is not true. A node then still ends TLS for the sign-in, and it sends the requests to the trusted node while the homelab is away. The activity log and the **Nodes** page name the condition that is not true.

When the trusted node takes the sign-in, these things change:

| What | Change |
| --- | --- |
| The certificate of the sign-in | Your Traefik ends TLS for the name, so it needs a certificate for it. A wildcard certificate for the domain covers it. HomeGAP orders the certificate of the nodes one more time, without the name. |
| An outage | The node sends the name of the sign-in to the trusted node. The trusted node signs a device in and gives its WireGuard key to the exit of each node. The device gets the exits only, and it needs a HomeGAP password. |
| An outage of the homelab and the trusted node | Nobody signs a device in. The sign-in does not go back to the nodes, because the nodes then read the tokens again. |
| The node of a device | A node that passes the name through cannot give the sign-in its id. The homelab reads the node from the tunnel of the device. The device gets the public names of that node a moment after it connects. |

The **Nodes** page shows who signs devices in during an outage. The activity log has an entry in the `sign-in` domain after each change, and `GET /api/status` has the mode in `signInMode`.

During an outage, the trusted node keeps the connection of an app that has a tunnel to the homelab. When the homelab answers again, it ends that connection, and the app connects to the homelab. A node that signs devices in does the same.

## The status page during an outage

With `status_page.enabled`, a node shows its "back shortly" page for the status page while the homelab is away. That page gives no information about the outage.

With a trusted node, the node sends the requests for the status page to the trusted node, over the mesh. The node still ends TLS for them. The page of the trusted node shows:

- The time since which the homelab is away.
- Each node, and whether it answers the trusted node.
- The time of the last message from the homelab.

The page is plain HTML with no script. It loads again every 30 seconds, and its status is 503 while the homelab is away.

## Checks from outside

The homelab is behind its own nodes, so it cannot open a public name as a visitor does. The trusted node can. Every 60 seconds, it opens each public name through each node. For each one, it connects to the public address of the node and reads the status of the answer.

- A check fails if the connection fails, if TLS fails, or if the status is 500 or more. A name that asks for a sign-in passes.
- A name that fails is an item under **Needs attention**, and thus an alert. If each name fails through a node, there is one item for that node.
- If the homelab also sees the service fail on that node, the two items have one cause. You get one message, for the service.
- The **Nodes** page shows the number of names that answer, and each name that fails with its error.
- Private names, wildcard names and paused services have no check.

## Limits

- This version takes one trusted node.
- If all nodes are down, the homelab and the trusted node cannot reach each other.
- If the trusted node and the homelab are away at the same time, a passthrough name gives a connection error.

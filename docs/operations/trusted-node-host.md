# Host a trusted node

This page is for a person who runs a trusted node for the owner of a HomeGAP homelab. It tells you what the node does on your machine and how to install, update and remove it.

## What you give

- Outgoing network: UDP to the nodes of the owner, and HTTPS.
- A little CPU, memory and disk.

You open no port, and you forward no port on your router. The owner gets no access to your machine and none to your network.

## What runs on your machine

One folder, `~/homegap-trusted`, and two containers in a network namespace of their own:

| Container | What it does |
| --- | --- |
| `homegap-trusted-traefik` | It shows a "back shortly" page for the sites of the owner while the homelab of the owner is away. |
| `homegap-trusted-agent` | It keeps encrypted WireGuard links to the nodes of the owner. |

- The containers publish no port. Only the nodes of the owner reach them, through the links that your machine opens.
- The containers have no Docker socket and no network of your machine. They cannot see or change your other containers.
- The firewall inside the namespace refuses each connection from your network.

Your machine holds the key of a certificate for the sites of the owner. Keep the machine as safe as your own services.

## Install

You need Docker with the Compose plugin, and a kernel with WireGuard. Each current Linux has it.

1. Run the line that the owner sent you:

    ```bash
    curl -fsSL https://vpn-join.example.net/<token>/install.sh | sh
    ```

2. The script asks if it can install the update service. Answer `y` if the node must update itself. See [Updates](#updates).
3. Read the check code of six words to the owner. The owner compares it and accepts your machine.

The line works for one machine and for 24 hours. If the script says that the invite is used or too old, ask the owner for a new line.

To use a different folder, run `export HOMEGAP_TRUSTED_DIR=/path/to/folder` first.

## Updates

When the owner upgrades HomeGAP, the node needs the same version. The node cannot replace its own containers. The script `~/homegap-trusted/update.sh` does it.

- **With the update service.** The script installs two systemd units. `homegap-trusted-update.path` watches one file, `~/homegap-trusted/update/request`. After a change of that file, `homegap-trusted-update.service` runs `update.sh` once, as your user. No process stays between two updates, and nothing polls.
- **Without it.** Nothing on your machine acts by itself. The owner tells you that the node is out of date. Then run:

    ```bash
    ~/homegap-trusted/update.sh
    ```

`update.sh` uses only the image repositories that the install wrote to the file `repositories`. It refuses each other image. After the update, it removes the images of the old version, and no other image of your machine.

## Remove

```bash
~/homegap-trusted/remove.sh
```

The script stops the two containers and removes their images, the update service and the folder. Tell the owner, who removes the node from HomeGAP and revokes its certificate.

## If something does not work

```bash
cd ~/homegap-trusted
docker compose ps
docker compose logs homegap-agent
```

| The log says | What to do |
| --- | --- |
| `the kernel of this machine has no WireGuard support` | Load the module with `sudo modprobe wireguard`, or use a kernel that has it. |
| `the invite is used or older than a day` | Ask the owner for a new line. Run `remove.sh` first. |
| `the owner declined this machine` | Ask the owner. Run `remove.sh` before a new install. |
| `the homelab gives no answer to the join` | Make sure that the machine has outgoing HTTPS. The agent tries again by itself. |

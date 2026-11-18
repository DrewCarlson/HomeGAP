# Host a trusted node

This page is for a person who runs a trusted node for the owner of a HomeGAP homelab. It tells you what the node does on your machine, and how to install, update and remove it.

## What the owner gets from you

- Outgoing network: UDP to the nodes of the owner, and HTTPS.
- A small quantity of CPU, memory and disk.

You open no port, and you forward no port on your router. The owner gets no access to your machine or to your network.

## What runs on your machine

The install makes one folder, `~/homegap-trusted`, and two containers that share one network namespace:

| Container | What it does |
| --- | --- |
| `homegap-trusted-traefik` | It ends TLS for the sites of the owner while the homelab of the owner is away. |
| `homegap-trusted-agent` | It keeps encrypted WireGuard links to the nodes of the owner, and it serves a "back shortly" page. |

The containers publish no port. Only the nodes of the owner reach them, through the links that your machine opens. The containers have no Docker socket and no access to the network of your machine, so they cannot change your other containers. A firewall in the namespace refuses each connection from your network.

!!! danger "Warning"
    Your machine holds the key of a certificate for the sites of the owner. Protect the machine as you protect your own services.

## Install

Your machine needs Docker with the Compose plugin, and Linux 5.6 or later for WireGuard.

1. Run the line that the owner sent you:

    ```bash
    curl -fsSL https://vpn-join.example.net/<token>/install.sh | sh
    ```

2. Answer the question about the update service. See [Updates](#updates).
3. Read the check code of six words to the owner. The owner compares it and accepts your machine.

The line is valid for one machine and for 24 hours. If the script reports that the invite is used or too old, ask the owner for a new line.

The script uses a different folder if `HOMEGAP_TRUSTED_DIR` has its path:

```bash
export HOMEGAP_TRUSTED_DIR=/srv/homegap-trusted
```

## Updates

When the owner upgrades HomeGAP, the node needs the same version. The node cannot replace its own containers, so the script `update.sh` in the folder does it.

| You answered | What happens |
| --- | --- |
| Yes to the update service | systemd watches the file `update/request` in the folder. After each change of that file, it runs `update.sh` one time, as your user. No process runs between two updates. |
| No | The owner tells you that the node is out of date. Then you run `update.sh`. |

The update service is two systemd units, `homegap-trusted-update.path` and `homegap-trusted-update.service`.

To update the node yourself, run:

```bash
~/homegap-trusted/update.sh
```

`update.sh` accepts only images from the repositories in the file `repositories`, which the install wrote. After the update, it removes the images of the old version, and no other image on your machine.

## Remove

```bash
~/homegap-trusted/remove.sh
```

The script stops the two containers. Then it removes their images, the update service and the folder. Tell the owner, who removes the node from HomeGAP and revokes its certificate.

## Troubleshooting

Read the state of the containers and the log of the agent:

```bash
cd ~/homegap-trusted
docker compose ps
docker compose logs homegap-agent
```

| The log shows | What to do |
| --- | --- |
| `the kernel of this machine has no WireGuard support` | Run `sudo modprobe wireguard`, or use a kernel that has WireGuard. |
| `the invite is used or older than a day` | Run `remove.sh`. Then ask the owner for a new line. |
| `the owner declined this machine` | Run `remove.sh`. Then ask the owner. |
| `the homelab gives no answer to the join` | Make sure that the machine has outgoing HTTPS. The agent tries again. |

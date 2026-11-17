package homegap.trust

import homegap.clients.SshSession.Companion.shQuote
import kotlinx.serialization.Serializable

/**
 * The stack of a trusted node and the scripts around it. The machine downloads the files from
 * the address of its invite, and `install.sh` writes them to one folder.
 *
 * The stack has two containers in one network namespace: Traefik, which holds the namespace and
 * ends TLS, and the agent of HomeGAP. It publishes no port, and it has no Docker socket and no
 * network of the host. `update.sh` on the machine is the only thing that changes the stack.
 */
object TrustedStack {
    /** The images of the stack. [revision] is the build of the HomeGAP image behind a tag that moves. */
    @Serializable
    data class Images(val homegap: String, val traefik: String, val revision: String? = null) {
        /** The lines of the `.env` file of the stack, which are also the lines of an update request. */
        fun env(): String = buildString {
            appendLine("$HOMEGAP_IMAGE=$homegap")
            appendLine("$TRAEFIK_IMAGE=$traefik")
            appendLine("$HOMEGAP_REVISION=${revision.orEmpty()}")
        }

        /** The repository of each image, which an update cannot change. */
        fun repositories(): String = buildString {
            appendLine("$HOMEGAP_IMAGE=${repository(homegap)}")
            appendLine("$TRAEFIK_IMAGE=${repository(traefik)}")
        }
    }

    const val HOMEGAP_IMAGE = "HOMEGAP_IMAGE"
    const val TRAEFIK_IMAGE = "TRAEFIK_IMAGE"
    const val HOMEGAP_REVISION = "HOMEGAP_REVISION"

    /** The folder of the stack on the machine, below the home of the user. */
    const val FOLDER = "homegap-trusted"

    /** The files of the agent in its container. */
    const val STATE_MOUNT = "/state"
    const val UPDATE_MOUNT = "/update"
    const val DYNAMIC_MOUNT = "/dynamic"
    const val CERTS_MOUNT = "/certs"

    /** What the install script writes for the agent: where and how to join. */
    const val TICKET_FILE = "join.json"

    /** The check code of the join. The install script prints it. */
    const val CHECK_CODE_FILE = "check-code"

    /** Why the agent cannot work on this machine. The install script prints it. */
    const val PROBLEM_FILE = "problem"

    /** `yes` if the machine has the update service. The install script writes it. */
    const val UPDATE_SERVICE_FILE = "update-service"

    /** The update that the homelab asks for, and the image that the agent runs. */
    const val REQUEST_FILE = "request"
    const val RUNNING_FILE = "status"

    const val PATH_UNIT = "homegap-trusted-update.path"
    const val SERVICE_UNIT = "homegap-trusted-update.service"

    /** The files that a machine can download with its invite, with the script first. */
    val FILES = listOf("install.sh", "compose.yml", "update.sh", "remove.sh", "traefik.yml", PATH_UNIT, SERVICE_UNIT)

    /** The repository of an image reference: the reference with no tag and no digest. */
    fun repository(image: String): String {
        val name = image.substringBefore('@')
        val tag = name.lastIndexOf(':')
        return if (tag > name.lastIndexOf('/')) name.substring(0, tag) else name
    }

    /** The file [name] for [invite] and its [token], or null for a name that the stack does not have. */
    fun file(name: String, invite: Invite, token: String, authorityKey: String): String? = when (name) {
        "install.sh" -> install(invite, token, authorityKey)
        "compose.yml" -> COMPOSE
        "update.sh" -> UPDATE
        "remove.sh" -> REMOVE
        "traefik.yml" -> TRAEFIK
        PATH_UNIT -> PATH_UNIT_TEXT
        SERVICE_UNIT -> SERVICE_UNIT_TEXT
        else -> null
    }

    /** What the agent needs for the join: the address with the token, its id and the key of the homelab. */
    @Serializable
    data class Ticket(val url: String, val node: String, val authorityKey: String)

    /** The one line that the owner of the machine runs. */
    fun command(invite: Invite, token: String): String = "curl -fsSL ${invite.base}/$token/install.sh | sh"

    private val COMPOSE = $$"""
        |# HomeGAP: the stack of a trusted node. Do not edit it: update.sh replaces the images, and
        |# your own changes go in compose.override.yml.
        |name: homegap-trusted
        |
        |x-logging: &logging
        |  driver: json-file
        |  options: { max-size: "10m", max-file: "3" }
        |
        |services:
        |  # Holds the network namespace of the stack and ends TLS for the names of the homelab while
        |  # the homelab is away. It publishes no port: only the nodes reach it, over the mesh.
        |  traefik:
        |    image: ${TRAEFIK_IMAGE}
        |    container_name: homegap-trusted-traefik
        |    restart: unless-stopped
        |    logging: *logging
        |    command: ["--configFile=/etc/traefik/traefik.yml"]
        |    cap_drop: [ALL]
        |    cap_add: [NET_BIND_SERVICE]
        |    security_opt: ["no-new-privileges:true"]
        |    volumes:
        |      - ./traefik:/etc/traefik:ro
        |
        |  # The agent of HomeGAP: the WireGuard links to the nodes, the tunnel to the homelab and
        |  # the firewall of the namespace. It has no Docker socket and no network of this machine.
        |  homegap-agent:
        |    image: ${HOMEGAP_IMAGE}
        |    container_name: homegap-trusted-agent
        |    restart: unless-stopped
        |    logging: *logging
        |    command: ["trusted-agent"]
        |    network_mode: service:traefik
        |    depends_on: { traefik: { condition: service_started, restart: true } }
        |    read_only: true
        |    tmpfs: ["/run", "/tmp"]
        |    # DAC_OVERRIDE: the agent is root, and the folders belong to the user of this machine.
        |    cap_drop: [ALL]
        |    cap_add: [NET_ADMIN, NET_RAW, DAC_OVERRIDE]
        |    security_opt: ["no-new-privileges:true"]
        |    environment:
        |      HOMEGAP_IMAGE: ${HOMEGAP_IMAGE}
        |      TRAEFIK_IMAGE: ${TRAEFIK_IMAGE}
        |      HOMEGAP_REVISION: ${HOMEGAP_REVISION:-}
        |    volumes:
        |      - ./state:$$STATE_MOUNT
        |      - ./update:$$UPDATE_MOUNT
        |      - ./traefik/dynamic:$$DYNAMIC_MOUNT
        |      - ./traefik/certs:$$CERTS_MOUNT
        |""".trimMargin()

    private val TRAEFIK = """
        |# HomeGAP: the Traefik of a trusted node. The agent writes its routes and its certificate.
        |global:
        |  checkNewVersion: false
        |  sendAnonymousUsage: false
        |entryPoints:
        |  websecure:
        |    address: ":443"
        |providers:
        |  file:
        |    directory: /etc/traefik/dynamic
        |    watch: true
        |log:
        |  level: INFO
        |""".trimMargin()

    private val PATH_UNIT_TEXT = """
        |# HomeGAP: starts the update of the trusted node when the homelab asks for one.
        |[Unit]
        |Description=HomeGAP trusted node: watch for an update request
        |
        |[Path]
        |PathChanged=@DIR@/update/$REQUEST_FILE
        |
        |[Install]
        |WantedBy=multi-user.target
        |""".trimMargin()

    private val SERVICE_UNIT_TEXT = """
        |# HomeGAP: runs the update of the trusted node once.
        |[Unit]
        |Description=HomeGAP trusted node: update the stack
        |
        |[Service]
        |Type=oneshot
        |User=@USER@
        |ExecStart=@DIR@/update.sh
        |""".trimMargin()

    private fun install(invite: Invite, token: String, authorityKey: String): String {
        val ticket = Ticket("${invite.base}/$token", invite.node, authorityKey)
        val files = FILES.drop(1).joinToString(" ")
        return $$"""
        |#!/bin/sh
        |# HomeGAP: makes this machine the trusted node "$${invite.node}".
        |# It writes one folder, starts two containers and opens no port.
        |set -eu
        |BASE=$${shQuote(ticket.url)}
        |NODE=$${shQuote(invite.node)}
        |DIR="${HOMEGAP_TRUSTED_DIR:-$HOME/$$FOLDER}"
        |say() { printf '%s\n' "$*"; }
        |fail() { say "homegap: $*" >&2; exit 1; }
        |
        |command -v docker >/dev/null 2>&1 || fail "Docker is not installed. See https://docs.docker.com/engine/install/"
        |docker compose version >/dev/null 2>&1 || fail "the Compose plugin of Docker is not installed"
        |docker info >/dev/null 2>&1 || fail "this user cannot use Docker. Use a user of the docker group, or sudo."
        |[ ! -e "$DIR/compose.yml" ] || fail "$DIR already has a trusted node. Run $DIR/remove.sh first."
        |
        |mkdir -p "$DIR/state" "$DIR/update" "$DIR/traefik/dynamic" "$DIR/traefik/certs"
        |for file in $$files; do
        |  curl -fsSL "$BASE/$file" -o "$DIR/$file.new" \
        |    || fail "cannot download $file. The invite is used or older than a day: ask for a new one."
        |  mv -f "$DIR/$file.new" "$DIR/$file"
        |done
        |mv -f "$DIR/traefik.yml" "$DIR/traefik/traefik.yml"
        |chmod 0755 "$DIR/update.sh" "$DIR/remove.sh"
        |cat > "$DIR/.env" <<'HOMEGAP_ENV'
        |$${invite.images.env().trimEnd()}
        |HOMEGAP_ENV
        |cat > "$DIR/repositories" <<'HOMEGAP_REPOSITORIES'
        |$${invite.images.repositories().trimEnd()}
        |HOMEGAP_REPOSITORIES
        |(umask 077; cat > "$DIR/state/$$TICKET_FILE") <<'HOMEGAP_TICKET'
        |$${TICKET_JSON.encodeToString(ticket)}
        |HOMEGAP_TICKET
        |
        |SERVICE=no
        |if [ -d /run/systemd/system ]; then
        |  ANSWER="${HOMEGAP_UPDATE_SERVICE:-}"
        |  if [ -z "$ANSWER" ] && [ -r /dev/tty ]; then
        |    say "HomeGAP can update this node by itself. For that, this script installs two systemd units:"
        |    say "  /etc/systemd/system/$$PATH_UNIT     watches the file $DIR/update/$$REQUEST_FILE"
        |    say "  /etc/systemd/system/$$SERVICE_UNIT  runs $DIR/update.sh once after a change, as $(id -un)"
        |    say "No process stays, and nothing polls. Without them, you run $DIR/update.sh when the owner asks."
        |    printf 'Install the update service? [Y/n] '
        |    read -r ANSWER < /dev/tty || ANSWER=n
        |    [ -n "$ANSWER" ] || ANSWER=y
        |  fi
        |  case "$ANSWER" in y|Y|yes|Yes|YES) SERVICE=yes ;; esac
        |else
        |  say "This machine has no systemd, so updates are manual: run $DIR/update.sh when the owner asks."
        |fi
        |if [ "$SERVICE" = yes ]; then
        |  SUDO=""
        |  [ "$(id -u)" = 0 ] || SUDO=sudo
        |  for unit in $$PATH_UNIT $$SERVICE_UNIT; do
        |    sed -e "s|@DIR@|$DIR|g" -e "s|@USER@|$(id -un)|g" "$DIR/$unit" | $SUDO tee "/etc/systemd/system/$unit" >/dev/null
        |  done
        |  $SUDO systemctl daemon-reload
        |  $SUDO systemctl enable --now $$PATH_UNIT >/dev/null
        |  say "Installed the update service."
        |fi
        |printf '%s\n' "$SERVICE" > "$DIR/state/$$UPDATE_SERVICE_FILE"
        |
        |cd "$DIR"
        |docker compose up -d || fail "the stack did not start"
        |say "Started the trusted node $NODE in $DIR."
        |WAITED=0
        |while [ ! -s "$DIR/state/$$CHECK_CODE_FILE" ] && [ ! -s "$DIR/state/$$PROBLEM_FILE" ] && [ "$WAITED" -lt 60 ]; do
        |  sleep 1
        |  WAITED=$((WAITED + 1))
        |done
        |if [ -s "$DIR/state/$$PROBLEM_FILE" ]; then fail "$(cat "$DIR/state/$$PROBLEM_FILE")"; fi
        |[ -s "$DIR/state/$$CHECK_CODE_FILE" ] || fail "the agent did not start. See: docker compose -f $DIR/compose.yml logs homegap-agent"
        |say ""
        |say "This machine asked to join. Its check code:"
        |say ""
        |say "    $(cat "$DIR/state/$$CHECK_CODE_FILE")"
        |say ""
        |say "The owner of the homelab sees the same words in the dashboard and accepts the node there."
        |say "To remove the node from this machine: $DIR/remove.sh"
        |""".trimMargin()
    }

    private val TICKET_JSON = kotlinx.serialization.json.Json

    /**
     * Brings the stack to the images of the request file. It accepts only the names of the stack,
     * each with the repository that the install wrote down, and it never runs a text of the
     * file. After the new stack runs, it removes the images of the old one, and no other image.
     */
    private val UPDATE = $$"""
        |#!/bin/sh
        |# HomeGAP: brings the stack of this trusted node to the version that the homelab asks for.
        |set -eu
        |DIR="$(cd "$(dirname "$0")" && pwd)"
        |cd "$DIR"
        |REQUEST="$DIR/update/$$REQUEST_FILE"
        |say() { printf '%s\n' "$*"; }
        |fail() { say "homegap: $*" >&2; exit 1; }
        |[ -s "$REQUEST" ] || { say "homegap: the homelab asks for no update"; exit 0; }
        |
        |cp -f .env .env.new
        |while IFS='=' read -r name value; do
        |  case "$name" in
        |    $$HOMEGAP_IMAGE|$$TRAEFIK_IMAGE)
        |      wanted=$(sed -n "s|^$name=||p" repositories)
        |      [ -n "$wanted" ] || fail "no repository is written down for $name"
        |      case "$value" in
        |        "$wanted":*) printf '%s' "${value#"$wanted":}" | grep -Eq '^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$' \
        |          || fail "the request has a tag that is not valid for $name" ;;
        |        "$wanted"@sha256:*) printf '%s' "${value#"$wanted"@sha256:}" | grep -Eq '^[0-9a-f]{64}$' \
        |          || fail "the request has a digest that is not valid for $name" ;;
        |        *) fail "the request names another repository for $name: the update stops" ;;
        |      esac ;;
        |    $$HOMEGAP_REVISION)
        |      # An empty revision is valid: the image has a tag that does not move.
        |      case "$value" in *[!A-Za-z0-9_.-]*) fail "the request has a revision that is not valid" ;; esac
        |      [ "${#value}" -le 64 ] || fail "the request has a revision that is too long" ;;
        |    "") continue ;;
        |    *) fail "the request has the unknown name $name: the update stops" ;;
        |  esac
        |  grep -v "^$name=" .env.new > .env.tmp || true
        |  printf '%s=%s\n' "$name" "$value" >> .env.tmp
        |  mv -f .env.tmp .env.new
        |done < "$REQUEST"
        |if cmp -s .env .env.new && [ "$(docker compose ps --status running -q | wc -l)" -ge 2 ]; then
        |  rm -f .env.new
        |  say "homegap: the stack already runs what the homelab asks for"
        |  exit 0
        |fi
        |
        |running() {
        |  [ "$(docker compose ps --status running -q | wc -l)" -ge 2 ] || return 1
        |  grep -qxF "$(sed -n "s|^$$HOMEGAP_IMAGE=||p" .env) $(sed -n "s|^$$HOMEGAP_REVISION=||p" .env)" "update/$$RUNNING_FILE" 2>/dev/null
        |}
        |started() {
        |  WAITED=0
        |  until running; do
        |    [ "$WAITED" -lt 90 ] || return 1
        |    sleep 2
        |    WAITED=$((WAITED + 2))
        |  done
        |}
        |OLD=$(docker compose images -q 2>/dev/null | sort -u)
        |cp -f .env .env.previous
        |mv -f .env.new .env
        |docker compose pull -q 2>/dev/null || say "homegap: could not pull, so the update uses the images of this machine"
        |if docker compose up -d && started; then
        |  NEW=$(docker compose images -q | sort -u)
        |  for image in $OLD; do
        |    # Only an image that the stack ran before and does not run now. No force: an image that
        |    # another container of this machine uses stays.
        |    printf '%s\n' "$NEW" | grep -qxF "$image" || docker image rm "$image" >/dev/null 2>&1 || true
        |  done
        |  rm -f .env.previous
        |  say "homegap: the trusted node runs the new version"
        |else
        |  mv -f .env.previous .env
        |  docker compose up -d || true
        |  fail "the new version did not start: the old version runs again"
        |fi
        |""".trimMargin()

    private val REMOVE = $$"""
        |#!/bin/sh
        |# HomeGAP: removes the trusted node from this machine: the stack, its images, the update
        |# service and this folder.
        |set -eu
        |DIR="$(cd "$(dirname "$0")" && pwd)"
        |cd "$DIR"
        |if [ -f /etc/systemd/system/$$PATH_UNIT ]; then
        |  SUDO=""
        |  [ "$(id -u)" = 0 ] || SUDO=sudo
        |  $SUDO systemctl disable --now $$PATH_UNIT >/dev/null 2>&1 || true
        |  $SUDO rm -f /etc/systemd/system/$$PATH_UNIT /etc/systemd/system/$$SERVICE_UNIT
        |  $SUDO systemctl daemon-reload
        |fi
        |IMAGES=$(docker compose images -q 2>/dev/null | sort -u)
        |# The agent is root in its container, so its files belong to root. The container removes them.
        |docker compose run --rm --no-deps --entrypoint sh homegap-agent -c \
        |  'rm -rf $$STATE_MOUNT/* $$UPDATE_MOUNT/* $$DYNAMIC_MOUNT/* $$CERTS_MOUNT/*' >/dev/null 2>&1 || true
        |docker compose down --remove-orphans
        |for image in $IMAGES; do docker image rm "$image" >/dev/null 2>&1 || true; done
        |cd /
        |rm -rf "$DIR"
        |printf '%s\n' "homegap: removed the trusted node from this machine"
        |""".trimMargin()
}

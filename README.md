# THE FULL GUIDE

A guide to take an idea of APIs from inception to marketplace listing.

This repository holds three zero-dependency Java APIs (QR + Code 128, XLSX to JSON, FuzzyMatch) that run in one JVM
and one container. This guide covers everything around the code too: buying and locking down a VPS, putting the
APIs behind Cloudflare without opening a port, deploying them, listing them on a marketplace, and load-testing them.

## Contents

1. [Overview](#1-overview)
   - [Live on RapidAPI](#live-on-rapidapi)
2. [Buy and secure the VPS](#2-buy-and-secure-the-vps)
3. [SSH from your PC](#3-ssh-from-your-pc)
4. [Docker on the VPS](#4-docker-on-the-vps)
5. [Cloudflare: domain and tunnel](#5-cloudflare-domain-and-tunnel)
6. [The APIs and how one JVM runs three](#6-the-apis-and-how-one-jvm-runs-three)
7. [Deploy the APIs on the VPS](#7-deploy-the-apis-on-the-vps)
8. [Listing on RapidAPI](#8-listing-on-rapidapi)
9. [OpenAPI specs: never list by hand](#9-openapi-specs-never-list-by-hand)
10. [Load test](#10-load-test)
11. [Reference](#11-reference)

### Placeholders used in this guide

Replace these with your own values. Never commit the real ones.

| Placeholder | Meaning |
| --- | --- |
| `example.com` | your domain |
| `<VPS_IP>` | your VPS address (IPv4 or IPv6) |
| `<admin-user>` | the admin user you create on the VPS |
| `<your-user>/<repo>` | your GitHub account and repository |
| `<YOUR_SECRET>` | a secret value; in this guide it is typed at a hidden prompt or generated on the server, never shown (except throwaway test values for local runs) |

---

## 1. Overview

### What is built

| API | Public host | Routes |
| --- | --- | --- |
| QR + Code 128 | `qr.example.com` | `GET\|POST /qr`, `GET\|POST /code128` |
| XLSX to JSON | `xlsx.example.com` | `POST /convert`, `POST /inspect` |
| FuzzyMatch | `fuzzy.example.com` | `GET\|POST /similarity`, `POST /match`, `POST /dedupe` |

All three run in **one JVM** on the JDK's built-in `HttpServer`, in **one Docker container**, with **no third-party
libraries**. The container picks the API from the `Host` header of each request.

### The whole path

```mermaid
flowchart LR
    C["Consumer"] --> G["Marketplace gateway<br/>adds X-RapidAPI-Proxy-Secret"]
    G --> E["Cloudflare edge<br/>HTTPS ends here"]
    E --> T["Tunnel<br/>opened outbound by the VPS"]
    T --> K["Connector container<br/>on Docker network edge"]
    K -->|"http://foundry:8080"| A["API container foundry"]
    A --> H["Host router"]
    H --> L["Lane: FAST or HEAVY"]
    L --> X["Handler"]
```

How to read it:

- The **consumer** calls the marketplace. The **gateway** checks their key and plan, then forwards the request with
  a per-API secret header, which proves it came through the gateway.
- **Cloudflare** serves HTTPS for `*.example.com`. It sends the request down a **tunnel** that the VPS itself opened
  *outbound*, so the VPS needs no open inbound port for the APIs.
- The **connector container** (`cloudflared`) sits on a Docker network named `edge` and forwards the request over
  plain HTTP to `http://foundry:8080`, which is the API container.
- Inside the JVM, the **Host router** picks the API, the API's admission control picks a **lane** (a bounded thread
  pool), and the **handler** does the work.

### What you will have at the end

- A VPS that accepts only SSH with keys, behind a firewall, with automatic security updates.
- Three APIs on your own subdomains over HTTPS, with no inbound port open for them.
- One container built on the VPS from this repository, running as non-root with a read-only filesystem.
- A separate secret per API, kept only in a `.env` file on the VPS.
- Three marketplace listings created by importing an OpenAPI file, with a free plan that has a hard quota.
- Load-test numbers from your own server to base those quotas on.

---

## Live on RapidAPI

The three APIs from this repository are listed on RapidAPI:

| API | Routes | Listing |
| --- | --- | --- |
| QR + Code 128 | `GET\|POST /qr`, `GET\|POST /code128` | https://rapidapi.com/PadmanavaMukhopadhyay/api/qr-barcode-generator1 |
| XLSX to JSON | `POST /convert`, `POST /inspect` | https://rapidapi.com/PadmanavaMukhopadhyay/api/xlsx-to-json-converter1 |
| FuzzyMatch | `GET\|POST /similarity`, `POST /match`, `POST /dedupe` | https://rapidapi.com/PadmanavaMukhopadhyay/api/fuzzymatch2 |

---

## 2. Buy and secure the VPS

> This part is written from the author's own setup (December 2026). It was not re-audited for this guide and is
> not verified against the files in this repository. Check each command against your distribution's documentation.

Any provider works. The author used a KVM VPS with 4 cores and about 15 GB of RAM, running an Ubuntu LTS release. The
API container itself is capped at 2 CPUs and 1 GB (see `docker-compose.yaml`), so a smaller machine also works.

**The end state:** only SSH is reachable from the internet. **No inbound port is opened for the APIs.** They are
reached only through the outbound Cloudflare tunnel (part 5).

### 2.1 First login

Use the root password or key your provider gave you. The command is the same in PowerShell and Linux/macOS:

```bash
ssh root@<VPS_IP>
```

### 2.2 Update the system

```bash
apt update && apt full-upgrade -y
```

### 2.3 Create an admin user with sudo

```bash
adduser <admin-user>
usermod -aG sudo <admin-user>
```

You add this user to the `docker` group later, in part 4. Group changes take effect only after a **fresh login**.

### 2.4 Install your SSH key for the admin user

Do [3.1](#31-create-a-key-on-your-pc) and [3.2](#32-put-the-public-key-on-the-vps) now. Then open a **second**
terminal and check that this works without a password prompt (your key passphrase is fine):

```bash
ssh <admin-user>@<VPS_IP>
```

Keep the first session open until 2.5 is done and checked. If something goes wrong, it is your way back in.

### 2.5 SSH: keys only, no root login

**Gotcha:** files in `/etc/ssh/sshd_config.d/*.conf` are read *before* the rest of the main config, and for most
settings the **first value read wins**. Cloud-init images often ship a file there that sets
`PasswordAuthentication yes`. That file silently beats your edit to `/etc/ssh/sshd_config`.

First, find what is already there:

```bash
sudo grep -rn -e PasswordAuthentication -e PermitRootLogin /etc/ssh/sshd_config.d/
```

Change every `yes` that turns up to `no` (with `sudo nano <file>`). Then add a file whose name sorts first, so its
values win:

```bash
printf 'PermitRootLogin no\nPasswordAuthentication no\nKbdInteractiveAuthentication no\nPubkeyAuthentication yes\n' | sudo tee /etc/ssh/sshd_config.d/00-hardening.conf
```

Check the syntax, restart, and then check what is **actually in effect**. `sshd -t` only checks syntax. `sshd -T`
prints the effective settings.

```bash
sudo sshd -t && sudo systemctl restart ssh
sudo sshd -T | grep -i -e permitrootlogin -e passwordauthentication
```

Expect `permitrootlogin no` and `passwordauthentication no`. Then, from your PC, check that `ssh root@<VPS_IP>` is now
refused while `ssh <admin-user>@<VPS_IP>` still works.

### 2.6 Firewall (ufw)

Allow SSH **before** you enable the firewall, or you lock yourself out:

```bash
sudo ufw allow OpenSSH
sudo ufw default deny incoming
sudo ufw default allow outgoing
sudo ufw enable
sudo ufw status verbose
```

Do not add rules for 80, 443 or 8080. The APIs do not need them.

### 2.7 fail2ban

Put your settings in `jail.local`, never in `jail.conf`, which updates overwrite. The `[sshd]` jail needs
`enabled = true`:

```bash
sudo apt install -y fail2ban
printf '[sshd]\nenabled = true\n' | sudo tee /etc/fail2ban/jail.local
sudo systemctl enable fail2ban
sudo systemctl restart fail2ban
sudo fail2ban-client status sshd
```

The last command should list the `sshd` jail with its counters. If it says the jail does not exist, the jail is not
enabled.

### 2.8 Automatic security updates

```bash
sudo apt install -y unattended-upgrades
sudo dpkg-reconfigure -plow unattended-upgrades
```

Answer **Yes** to enable them.

---

## 3. SSH from your PC

> Standard OpenSSH and tmux usage as the author ran it. Not verified against the files in this repository.

### 3.1 Create a key on your PC

Set a passphrase when asked. The command is the same in PowerShell (Windows 10/11 ship OpenSSH) and Linux/macOS:

```bash
ssh-keygen -t ed25519 -C "laptop"
```

This creates a private key `id_ed25519` (never copy it anywhere) and a public key `id_ed25519.pub` in your `.ssh`
folder.

### 3.2 Put the public key on the VPS

PowerShell (Windows has no `ssh-copy-id`):

```powershell
Get-Content $env:USERPROFILE\.ssh\id_ed25519.pub | ssh <admin-user>@<VPS_IP> "umask 077; mkdir -p ~/.ssh; cat >> ~/.ssh/authorized_keys; chmod 700 ~/.ssh; chmod 600 ~/.ssh/authorized_keys"
```

Linux/macOS:

```bash
ssh-copy-id -i ~/.ssh/id_ed25519.pub <admin-user>@<VPS_IP>
```

**Permissions matter.** SSH silently ignores `authorized_keys` if the permissions are loose or the owner is wrong.
You then get a password prompt, or after 2.5 a plain "Permission denied". On the VPS, check with:

```bash
ls -ld ~/.ssh ~/.ssh/authorized_keys
```

You want `drwx------` (700) on the folder and `-rw-------` (600) on the file, both owned by `<admin-user>`. If you
created them as root, fix the owner:

```bash
sudo chown -R <admin-user>:<admin-user> /home/<admin-user>/.ssh
```

### 3.3 SSH config: keep-alive and a short name

Edit `$env:USERPROFILE\.ssh\config` (PowerShell: `notepad $env:USERPROFILE\.ssh\config`) or `~/.ssh/config`
(Linux/macOS):

```text
Host vps
    HostName <VPS_IP>
    User <admin-user>
    IdentityFile ~/.ssh/id_ed25519

Host *
    ServerAliveInterval 60
    ServerAliveCountMax 3
```

The keep-alive sends a probe every 60 s and drops a dead connection after 3 missed replies, instead of freezing.
Now `ssh vps` is enough.

### 3.4 Copy files with scp

PC to VPS (PowerShell / Linux-macOS):

```powershell
scp .\notes.txt vps:~/
```

```bash
scp ./notes.txt vps:~/
```

VPS to PC (same in both; `-r` copies a folder):

```bash
scp -r vps:~/results ./results
```

Without the `vps` alias and with an **IPv6** address, put the address in square brackets. In PowerShell, quote the
whole target:

```powershell
scp .\notes.txt "<admin-user>@[<VPS_IP>]:~/"
```

```bash
scp ./notes.txt '<admin-user>@[<VPS_IP>]:~/'
```

`scp` only copies. It does not sync or delete, and it overwrites a file of the same name at the target without
asking.

### 3.5 Long jobs belong in tmux

A dropped SSH connection kills whatever runs in it. A build or a load test can take minutes, so run them in tmux:

```bash
tmux new-session -s work      # start a named session
# ... run the long job ...
# detach: press Ctrl+B, release, then press D
tmux attach -t work           # come back later, even from a new SSH login
tmux ls                       # list sessions
```

### 3.6 Gotcha: tmux and the docker group

A tmux **server** keeps the group membership it had when it started. If it was started before you were added to the
`docker` group (part 4), every shell inside it still lacks that group. `docker` then says *permission denied*, even
though `groups` in a fresh SSH login shows `docker`.

Fix it one of two ways:

```bash
sg docker -c "docker compose ps"     # run one command with the docker group
```

```bash
tmux kill-server                      # ends ALL tmux sessions; then start a new one from a fresh login
```

---

## 4. Docker on the VPS

### 4.1 Install Docker Engine and the compose plugin

Follow Docker's official instructions for your distribution: <https://docs.docker.com/engine/install/>. This guide
does not repeat them, because the package steps change over time.

Check:

```bash
docker --version
docker compose version
```

### 4.2 Let the admin user run docker

```bash
sudo usermod -aG docker <admin-user>
```

Log out and log in again (see the tmux gotcha in 3.6), then check:

```bash
groups
docker run --rm hello-world
```

Membership of the `docker` group is equivalent to root on that machine, so give it only to your admin user.

### 4.3 Install git

```bash
sudo apt install -y git
```

**The VPS needs only Docker and git.** No JDK and no Maven. The `Dockerfile` builds in stages:

1. **Build stage:** `maven:3-eclipse-temurin-25-noble` copies `pom.xml` and `src/` and runs `mvn -q -B package`.
2. **Trim:** `jdeps` lists the modules the jar needs, and `jlink` builds a small Java runtime with only those.
3. **Runtime stage:** `ubuntu:24.04` with that runtime and the jar, running as a non-root user `app`.

### 4.4 Create the shared network once

```bash
docker network create edge
docker network ls
```

`edge` is the network that the tunnel connector and every API stack join. Containers on it reach each other by
container or service name, for example `http://foundry:8080`.

### 4.5 Folder layout

```text
~/stacks/
├── infra/        the Cloudflare connector (part 5): its compose file and its .env
└── <repo>/       this repository (part 7): docker-compose.yaml and its .env
```

### 4.6 Conventions for every stack

| Rule | Why |
| --- | --- |
| Join `edge` as an **external** network | The network outlives any one stack, and the connector can reach every service on it. |
| Use `expose` (or nothing), **never `ports`** | `ports` publishes on the VPS's network interface and bypasses the tunnel. Docker's published ports can also bypass ufw rules. |
| `.env` next to the compose file, `chmod 600`, never in git | It holds secrets. This repository's `.gitignore` already lists `.env`. |
| `restart: unless-stopped` | Containers come back after a reboot or crash, but stay down if you stopped them yourself. |

The external-network part of a compose file looks like this (taken from this repository's `docker-compose.yaml`):

```yaml
networks:
  edge:
    external: true
```

This repository's compose file has neither `ports` nor `expose`. The `Dockerfile` declares `EXPOSE 8080 9090`, and
containers on `edge` reach those ports directly. Port 8080 is the public API port (reached through the tunnel).
Port 9090 is the admin port and is never given a tunnel route.

---

## 5. Cloudflare: domain and tunnel

> Written from the author's setup (December 2026). Cloudflare's dashboard changes often, so menu names may differ.
> Not verified against the files in this repository.

### 5.1 Put the domain on Cloudflare

1. In Cloudflare, add your domain `example.com` and choose the **Free** plan.
2. Review the DNS records Cloudflare scanned from your current provider. Keep the ones you still need (mail, for
   example) and delete the rest. The APIs need no record you create by hand.
3. At your registrar, **turn DNSSEC off before you change the nameservers.** Otherwise the old DNSSEC data no longer
   matches the new nameservers and the domain can stop resolving.
4. At your registrar, replace the existing nameservers with the **two** nameservers Cloudflare shows you.
5. Wait until Cloudflare shows the domain as **Active**. This can take from minutes to many hours.

### 5.2 Create the tunnel and store its token

1. In the dashboard, open **Networking**, then **Tunnels** (older documentation calls this area Zero Trust).
2. Create a tunnel of type **Cloudflared** and give it a name.
3. When it shows the install command for the connector, copy only the **token**: the long string after `--token`.
   Never paste the token anywhere else: not in chat, not in an issue, not in git.

On the VPS, save the token with a hidden prompt. The command refuses to overwrite an existing `.env`:

```bash
mkdir -p ~/stacks/infra && cd ~/stacks/infra && umask 077 && if [ -e .env ]; then echo ".env already exists, not overwriting it"; else read -rsp 'Paste tunnel token, then Enter: ' T && echo && printf '%s=%s\n' CLOUDFLARE_TUNNEL_TOKEN "$T" > .env && unset T && ls -l .env; fi
```

`ls -l` should show `-rw-------`. The value is never shown on screen.

### 5.3 Run the connector as a container on `edge`

Create `~/stacks/infra/compose.yaml`. This is the **standard form; check Cloudflare's current docs. Not verified
here.**

```yaml
services:
  cloudflared:
    image: cloudflare/cloudflared:latest
    container_name: cloudflared
    command: tunnel --no-autoupdate run
    environment:
      TUNNEL_TOKEN: ${CLOUDFLARE_TUNNEL_TOKEN}
    networks:
      - edge
    restart: unless-stopped

networks:
  edge:
    external: true
```

Compose reads `CLOUDFLARE_TUNNEL_TOKEN` from the `.env` file next to this file. Start the connector and check it:

```bash
cd ~/stacks/infra && docker compose up -d
docker logs cloudflared 2>&1 | grep "Registered tunnel connection"
```

You should see one or more `Registered tunnel connection` lines, and the tunnel should show **Healthy** in the
dashboard. Do not run `docker compose config` or `docker inspect` here: both print the token.

### 5.4 Add the three routes

In the tunnel, choose **Add route**, then **Published application**, once per API:

| Subdomain | Domain | Path | Service URL |
| --- | --- | --- | --- |
| `qr` | `example.com` | *(empty)* | `http://foundry:8080` |
| `xlsx` | `example.com` | *(empty)* | `http://foundry:8080` |
| `fuzzy` | `example.com` | *(empty)* | `http://foundry:8080` |

Rules for the service URL:

- Use **plain HTTP**. HTTPS ends at Cloudflare's edge, and the last hop runs inside the tunnel and the `edge` network.
- Use the **container or service name** (`foundry` is the service name in this repository's `docker-compose.yaml`).
  Never use `localhost`, which inside the connector container is the connector itself. Never use an IP address,
  because container addresses change.
- Cloudflare creates the DNS CNAME record for each subdomain itself.
- **Check the spelling of each subdomain.** A typo here once cost the author a test run.

All three routes point at the same container. That works because the original `Host` header (`qr.example.com`,
`xlsx.example.com` or `fuzzy.example.com`) reaches the container, and the container routes on it. **In the author's
setup the Host header arrived unchanged.** If yours does not, Cloudflare offers a per-route "HTTP Host Header"
setting that can be set to the public hostname (**not verified**).

Until part 7 is done, these routes return an error page, because nothing is listening on `foundry:8080` yet.

### 5.5 Two security settings

- **Turn Browser Integrity Check OFF** (Security, then Bots). It blocked the marketplace's health check, which is
  not a browser.
- **Keep Access (Cloudflare's login wall) off** on the API routes. The gateway cannot log in.

### 5.6 Test from your PC, not from the VPS

Testing from your PC goes over the same public path consumers use. In PowerShell, write `curl.exe`, because plain
`curl` in Windows PowerShell 5 is an alias for `Invoke-WebRequest`:

```powershell
curl.exe -s https://qr.example.com/health
```

```bash
curl -s https://qr.example.com/health
```

After part 7 this returns `{"status":"UP","api":"qr","version":"0.1.0"}`. Repeat it for `xlsx` and `fuzzy`.

---

## 6. The APIs and how one JVM runs three

### 6.1 The three APIs

| API | Host (`<name>.localhost` always works too) | Routes | Lane | Permits | Max body | Timeout |
| --- | --- | --- | --- | --- | --- | --- |
| QR + Code 128 | `qr.example.com` | `GET\|POST /qr`, `GET\|POST /code128` | FAST | 8 | 8 KB | 2 s |
| XLSX to JSON | `xlsx.example.com` | `POST /convert`, `POST /inspect` | HEAVY | 3 | 5 MB | 15 s |
| FuzzyMatch | `fuzzy.example.com` | `GET\|POST /similarity`, `POST /match`, `POST /dedupe` | HEAVY | 6 | 4 MB | 10 s |

Every API also answers `GET /health` without authentication. Sources: the constructors in `QrBarcode.java`,
`XlsxToJson.java` and `FuzzyMatch.java`, and the timeouts in `Template.java`.

### 6.2 One request, start to finish

1. **One `HttpServer`** (the JDK's own, `com.sun.net.httpserver`) listens on port 8080 with one context `/`. Each
   request gets its own **virtual thread**. (`Server.java`)
2. **The Host router** lower-cases the `Host` header, strips `:port` and one trailing dot, and looks up the API. A
   missing `Host` gives `400`, an unknown one `404`. `X-Forwarded-Host` is ignored on purpose. (`Server.java`)
3. **`Template.handle`** runs the same steps for every API. The method is `final`, so no API can reorder them.
   This is the Template Method pattern (`Template.java`):
   1. `GET /health`: answer right away, with no secret and no lane.
   2. Secret check: `503 service not configured` if the API has no secret, `403` if the header is wrong or missing.
   3. Exact route lookup: `404` for an unknown path, `405` with an `Allow` header for a wrong method.
   4. **Permit:** take one of the API's permits for its lane without waiting. If none is left, answer
      `503 server busy, retry shortly` with `Retry-After: 1`.
   5. Body (POST): a `Content-Length` over the cap gives `413` without reading the body. Otherwise the body is read
      with the cap.
   6. Build the request context (method, path, query, body, request id).
   7. Run the handler on the lane and wait up to the route's timeout. A timeout gives `503 request timed out` with
      `Retry-After: 1`.
   8. Map the result: a reply, an API error with its status, a bad parameter (`400`), or anything else (`500`, with
      details only in the log).
   9. Write the response once and close.
   10. Release the permit, count metrics, log one line.

### 6.3 Lanes and permits

A **lane** is a fixed pool of platform threads with a queue of 8 (`Server.java`: `LANE_QUEUE = 8`).

| Lane | Used by | Threads | With `cpus: 2.0` | Queue |
| --- | --- | --- | --- | --- |
| FAST | `/qr`, `/code128` | `max(1, cores / 2)` | 1 | 8 |
| HEAVY | all XLSX and Fuzzy routes | `cores` | 2 | 8 |

You can override the thread counts with `APIFOUNDRY_FAST_THREADS` and `APIFOUNDRY_HEAVY_THREADS`.

- **Bulkhead.** QR has its own lane, so a burst of slow `/dedupe` calls cannot take QR's threads.
- **Permits are taken before the upload.** At most QR 8, XLSX 3 and Fuzzy 6 requests per API are in flight at once,
  including ones still uploading or queued. That caps memory. The next request gets an immediate `503`.
- **503, not 429.** The marketplace already uses 429 for plan limits, and a 429 from the server would look like the
  caller's fault.
- **Timeouts stop the work.** A timed-out task is removed from the queue or its thread is interrupted. Long loops
  call `Template.checkpoint()`, so the CPU is freed rather than spent on an answer nobody reads.

### 6.4 The image and the container

- **jlink runtime.** The `Dockerfile` asks `jdeps` which modules the jar needs and builds a runtime with only those.
  They are `java.base` and `jdk.httpserver`, since there is no ImageIO or AWT (own PNG
  writer, own fonts, own zip/XML/JSON code).
- **Hardened container** (`docker-compose.yaml`, `Dockerfile`):

| Setting | Value |
| --- | --- |
| User | non-root `app` |
| CPU / memory | `cpus: 2.0`, `mem_limit: 1g`; JVM heap at most 75% (`-XX:MaxRAMPercentage=75`) |
| Filesystem | `read_only: true`, with a `tmpfs` on `/tmp` |
| Privileges | `cap_drop: [ALL]`, `no-new-privileges:true` |
| Network | only `edge` (external), no published ports |
| Health check | `java ... tech.apifoundry.Main --healthcheck` every 30 s, which calls the admin port's `/health` |
| Logs | json-file, 10 MB × 3 files |
| HTTP server limits | `-Dsun.net.httpserver.maxReqTime=30 -Dsun.net.httpserver.maxRspTime=60` |

The admin server on port 9090 (`/health`, `/metrics`) is reachable only inside the Docker network. It has no tunnel
route.

### 6.5 Adding a fourth API

1. Write one new class that extends `Template` and registers its routes in its constructor, after `super(...)`.
2. Register it in `Main.java`. This takes two small edits: add the name to the `KNOWN` list, and add a `case` to the `switch` that
   builds each API (the last API is built in the `default` branch, so that branch changes too).

For a working example, read the constructor of `QrBarcode.java`: it sets up the API and registers its routes.

It then gets `ECHO_PROXY_SECRET` and `ECHO_HOSTS` from the environment, like the others (`Main.java` builds the
variable names from the API name).

---

## 7. Deploy the APIs on the VPS

### 7.1 Clone the repository

```bash
mkdir -p ~/stacks && cd ~/stacks && git clone https://github.com/<your-user>/<repo>.git
```

### 7.2 Create the `.env` with three generated secrets

The secrets are generated on the VPS and never printed. The command refuses to overwrite an existing `.env`:

```bash
cd ~/stacks/<repo> && umask 077 && if [ -e .env ]; then echo ".env already exists, not overwriting it"; else printf 'QR_PROXY_SECRET=%s\nXLSX_PROXY_SECRET=%s\nFUZZY_PROXY_SECRET=%s\n' "$(openssl rand -hex 16)" "$(openssl rand -hex 16)" "$(openssl rand -hex 16)" > .env; fi
```

These are temporary values. In part 8 each one is replaced by the secret the marketplace gives that API.

### 7.3 Use your own domain

The hostnames come from `QR_HOSTS`, `XLSX_HOSTS` and `FUZZY_HOSTS`, each a comma-separated list (`Main.java`).
`<name>.localhost` is always added, for local tests. **With none of these set, an API answers only on
`<name>.localhost`**, so set them to your own hostnames. If you don't, requests from your tunnel get
`404 Unknown host`.

```bash
cd ~/stacks/<repo> && printf 'QR_HOSTS=qr.example.com\nXLSX_HOSTS=xlsx.example.com\nFUZZY_HOSTS=fuzzy.example.com\n' >> .env && chmod 600 .env && cut -d= -f1 .env
```

`cut` prints the variable **names** only. You should see six of them. The same hostname may not be used by two APIs:
the server refuses to start (`Server.java`).

### 7.4 Build and start

```bash
cd ~/stacks/<repo> && umask 022 && docker compose up -d --build
```

`umask 022` returns the shell to the usual default. The first build downloads the base images
and takes a few minutes. Then:

```bash
docker compose ps
docker compose logs --tail 20 foundry
```

After the health check's start period (20 s) plus one interval (30 s), the status shows **(healthy)**. The log shows
one start-up line per API with its hostnames and whether its secret is set. The secret itself is never logged.

### 7.5 How authentication works

- Every request except `GET /health` must carry the header **`X-RapidAPI-Proxy-Secret`** with **that API's own
  secret**. One API's secret never opens another API.
- The server stores only a SHA-256 digest of each secret and compares digests with `MessageDigest.isEqual`, a
  **constant-time** compare (`Template.java`).
- A wrong or missing header gets `403`.
- **Fail closed:** an API whose secret is not set answers `503 service not configured` on its protected routes. Its
  `/health` and the other APIs keep working.

### 7.6 First test inside the Docker network

No port is published, so test from a throwaway container on `edge`. curl can set any `Host` header. The JDK
`HttpClient` refuses a custom `Host` by default (the load test in part 10 turns that on with a system property).

The `curlimages/curl` image and its use with `--entrypoint sh` below are **not verified** here. The body of `sh -c`
is in **single quotes**, so `$QR_PROXY_SECRET` is expanded *inside* the container from `--env-file`, never by your
own shell, and never appears on a command line.

```bash
cd ~/stacks/<repo>
docker run --rm --network edge curlimages/curl -s -H "Host: qr.localhost" http://foundry:8080/health
docker run --rm --network edge --env-file .env --entrypoint sh curlimages/curl -c 'curl -s -o /dev/null -w "%{http_code}\n" -H "Host: qr.localhost" -H "X-RapidAPI-Proxy-Secret: $QR_PROXY_SECRET" "http://foundry:8080/qr?data=hello&format=base64"'
docker run --rm --network edge --env-file .env --entrypoint sh curlimages/curl -c 'curl -s -o /dev/null -w "%{http_code}\n" -H "Host: qr.localhost" -H "X-RapidAPI-Proxy-Secret: $XLSX_PROXY_SECRET" "http://foundry:8080/qr?data=hello&format=base64"'
```

Expect `{"status":"UP","api":"qr",...}`, then `200`, then `403` (the XLSX secret must not open QR).

### 7.7 Replace one secret later

Use a hidden prompt, so the value is never shown or saved in your shell history. This example replaces
`QR_PROXY_SECRET`. For another API, change both occurrences of the name.

```bash
cd ~/stacks/<repo> && read -rsp 'Paste secret, then Enter: ' S && echo && grep -v '^QR_PROXY_SECRET=' .env > .env.new && printf 'QR_PROXY_SECRET=%s\n' "$S" >> .env.new && chmod 600 .env.new && mv .env.new .env && unset S
```

Environment changes need a new container, not just a restart:

```bash
docker compose up -d --force-recreate
docker compose ps
```

### 7.8 Checking state without leaking secrets

- Use `docker compose ps` and `docker compose logs`.
- **Never use `docker inspect`** on these containers. It prints every environment variable, secrets included.
- For the same reason, do not run `docker compose config` or `env` inside the container.

### 7.9 Updating

```bash
cd ~/stacks/<repo> && git pull && docker compose up -d --build
```

---

## 8. Listing on RapidAPI

> This is the author's flow as it stood in December 2026. The marketplace's web UI may change. Not verified against
> the files in this repository.

Create **one listing per API** (three in total). Each listing gets **its own proxy secret**, which goes into the
matching variable in the VPS `.env`.

### Step 1: Create the project

In **Studio**, choose **Add API Project**:

- **Name** and **description**. The description is required; an empty one is refused.
- **Category:** Tools. **Team:** Personal.
- **Preferred:** import an OpenAPI file right here, at creation (see [part 9](#9-openapi-specs-never-list-by-hand)).
  Importing later into an existing project caused trouble.

### Step 2: General tab

| Field | Value |
| --- | --- |
| Base URL | `https://<name>.example.com` (the route from part 5, for example `https://qr.example.com`) |
| Health Check URL | `/health` (it runs daily) |
| Certificates | empty |
| Visibility | **Private** until everything works |

Check these fields after an import too.

### Step 3: Endpoints

After an import, open each endpoint and check its method, parameters and examples. **Do not list `/health`.**

### Step 4: Put the proxy secret on the VPS

Open the **Gateway** tab, then **Firewall Settings** (not the Security tab), and copy the proxy secret. On the VPS,
store it with the hidden-prompt command from [7.7](#77-replace-one-secret-later), recreate the container, and check
that it is healthy. Until you do this, gateway calls get `403`.

### Step 5: Console test

Choose **View in Hub**, open an endpoint and press **Run**. This is the **only** test that goes through the whole
path: gateway, Cloudflare, tunnel, container.

- A file upload (`/convert`, `/inspect`) goes in the **Body** tab as form-data, not in Params.
- Set the default example of an image-returning parameter such as `format` to `base64`. The first console test then
  returns readable JSON instead of binary data.
- Do not run load through the console. Every call counts against a quota.

### Step 6: Monetize

| Setting | Value |
| --- | --- |
| Plan | free **BASIC** |
| Requests | **hard limit**, 500 per day |
| Rate limit | 60 per minute |
| Other plans | off |

In the BASIC plan's **Edit** dialog, tick the **Rate Limit** box (it defaults to 25 per minute) and set 60 per minute.

Base these numbers on your own load test (part 10). **Do this before step 7:** a public free plan without a hard
quota can be called without limit.

### Step 7: Make it public

Only after the health check passes, a console test passes, and Monetize is set.

### When the health check fails

The author hit these three causes:

| Cause | Fix |
| --- | --- |
| Cloudflare **Browser Integrity Check** blocked the checker | Turn it off (5.5) |
| The Base URL used `http://` | Use `https://` |
| The test editor's **HTTP GET** step had no **Variable name** | Set one, such as `apiResponse`. Without it every assertion fails with "key not found" |

---

## 9. OpenAPI specs: never list by hand

**OpenAPI** is the open standard for describing an HTTP API in one JSON or YAML file: its server, paths,
parameters, request bodies and responses. (It has nothing to do with OpenAI.) The marketplace can create a whole
listing, with every endpoint, parameter and example, from one such file.

> The rules and problems in this part come from the author's imports in December 2026. Not verified against the
> files in this repository.

### 9.1 Rules that imported cleanly

| Rule | Detail |
| --- | --- |
| Version and format | OpenAPI **3.0.3**, as **JSON** |
| No `oneOf` | Describe one shape per body or response |
| No `$ref` | Inline everything, even if it repeats |
| One example per response | Use a single `example`, not several |
| File upload | `multipart/form-data` with a field of `type: string`, `format: binary`. It shows as **BINARY**. |
| Fixed choices | An `enum` on a query parameter becomes a dropdown |
| Server | `servers[0].url` = `https://<name>.example.com` |
| Version | `info.version` = `v1` |
| Health | Do not list `/health` |

### 9.2 Import only when you create the project

- **Import the spec in the Add API Project dialog**, when you create the project.
- Uploading a spec through the **CI/CD** tab of an *existing* project gave a `504`, and then *"There is already a
  provisioning job running"*. The job keeps running in the background, so **do not click Save again**. The fix that
  worked: delete the project and create it again by import.
- Creating a project by import can show *"already created an api with the same name"* even though it worked. Check
  the project list, wait, and refresh before trying again.
- After the import, check the **General** tab anyway (part 8, step 2).

### 9.3 Method

1. Write the spec from the **real server behaviour**: parameters, defaults and limits from the source, error bodies
   from `Template.java` (`{"error":"<message>","status":<code>}`).
2. Call every route on your own server and **compare each example with the real output** before you import.
3. Import at project creation. Then check the General tab and every endpoint.

### 9.4 Worked example: `GET /similarity`

The parameters, defaults and the 10,000-character limit come from `FuzzyMatch.java`. The error body comes from
`Template.java`. The 200 example is taken from a real run for `Jon Smith` / `John Smyth`.
**Compare it with real output from your own server before you import.**

```json
{
  "openapi": "3.0.3",
  "info": {
    "title": "FuzzyMatch",
    "version": "v1",
    "description": "String similarity, fuzzy matching and de-duplication."
  },
  "servers": [
    { "url": "https://fuzzy.example.com" }
  ],
  "paths": {
    "/similarity": {
      "get": {
        "operationId": "similarity",
        "summary": "Every similarity metric for one pair of strings",
        "description": "Returns edit distances, Jaro and Jaro-Winkler, LCS, bigram and token scores, and fuzz ratios for a and b. With normalize=true (the default) both strings are NFKD-normalised, accents removed, lower-cased, and every character that is not a letter or digit becomes a space.",
        "parameters": [
          {
            "name": "a",
            "in": "query",
            "required": true,
            "description": "First string, at most 10,000 characters.",
            "schema": { "type": "string", "maxLength": 10000 },
            "example": "Jon Smith"
          },
          {
            "name": "b",
            "in": "query",
            "required": true,
            "description": "Second string, at most 10,000 characters.",
            "schema": { "type": "string", "maxLength": 10000 },
            "example": "John Smyth"
          },
          {
            "name": "normalize",
            "in": "query",
            "required": false,
            "description": "Normalise both strings before scoring.",
            "schema": { "type": "boolean", "default": true },
            "example": true
          }
        ],
        "responses": {
          "200": {
            "description": "All metrics for the pair.",
            "content": {
              "application/json": {
                "schema": {
                  "type": "object",
                  "properties": {
                    "a": { "type": "string" },
                    "b": { "type": "string" },
                    "normalized": { "type": "object", "nullable": true },
                    "scores": { "type": "object" },
                    "fuzz": { "type": "object" }
                  }
                },
                "example": {
                  "a": "Jon Smith",
                  "b": "John Smyth",
                  "normalized": { "a": "jon smith", "b": "john smyth" },
                  "scores": {
                    "levenshtein": { "distance": 2, "similarity": 0.8 },
                    "damerauLevenshtein": { "distance": 2, "similarity": 0.8 },
                    "optimalStringAlignment": { "distance": 2, "similarity": 0.8 },
                    "hamming": null,
                    "jaro": 0.8963,
                    "jaroWinkler": 0.917,
                    "longestCommonSubsequence": { "length": 8, "similarity": 0.8 },
                    "longestCommonSubstring": { "value": "n sm", "length": 4 },
                    "diceBigram": 0.5333,
                    "jaccardTokens": 0,
                    "cosineTokens": 0
                  },
                  "fuzz": {
                    "ratio": 84.21,
                    "partialRatio": 77.78,
                    "tokenSortRatio": 84.21,
                    "tokenSetRatio": 84.21,
                    "partialTokenRatio": 77.78,
                    "wRatio": 84.21
                  }
                }
              }
            }
          },
          "503": {
            "description": "Server busy: all permits for this API are in use. Retry after the number of seconds in Retry-After.",
            "headers": {
              "Retry-After": {
                "description": "Seconds to wait before retrying.",
                "schema": { "type": "integer" }
              }
            },
            "content": {
              "application/json": {
                "schema": {
                  "type": "object",
                  "properties": {
                    "error": { "type": "string" },
                    "status": { "type": "integer" }
                  }
                },
                "example": { "error": "server busy, retry shortly", "status": 503 }
              }
            }
          }
        }
      }
    }
  }
}
```

The marketplace also documents a CI/CD provisioning API (not tested here) and a platform API that is available on
Enterprise plans only.

---

## 10. Load test

`loadtest/LoadTest.java` is a single-file load tester that uses only the Java standard library. There is no build
step: `java LoadTest.java`.

> **Point it only at your own instance, inside your own Docker network.** It is designed to overload the target.

### 10.1 What it measures

1. **Where each API starts refusing work.** Past its permits (QR 8, XLSX 3, Fuzzy 6), each API should answer `503`
   at once, and never with other errors or dropped connections.
2. **Throughput and latency** of every route at a few concurrency levels.
3. **Isolation:** `/qr` alone, then `/qr` again while `/convert` and `/match` are flooded.

**Closed loop:** each of the `c` workers sends its next request only after the previous response has been read in
full. Concurrency never exceeds `c`, which makes the numbers stable, but it **understates bursts**: real clients do
not wait for each other.

### 10.2 Phases

| Phase | Runs (c = concurrent workers; "clean" = should be all 200, "over" = past the permits, 503 expected) |
| --- | --- |
| 0 Sanity | `GET /health` on each host must return the right `"api"`. Then one request to each of the 7 routes plus `/convert` with a 2-row workbook; all `200`, and `X-Row-Count` must match. Otherwise it stops with exit code 2 |
| Warm-up | 3 s at c=2 on each route, not reported |
| 1 QR | `/qr` c=2 clean, c=8 clean, c=50 over, c=200 over; `/code128` c=8 clean |
| 2 XLSX | `/convert` c=1 clean, c=3 clean, c=10 over; `/inspect` c=3 clean |
| 3 Fuzzy | `/similarity` c=4 clean, c=20 over; `/match` (500 choices) c=6 clean; `/dedupe` (200 items) c=6 clean |
| 4 Isolation | `/qr` c=5 alone; then `/convert` c=10 and `/match` c=10 flood, a 1 s ramp, and `/qr` c=5 measured during the flood |

Each run lasts `SECS` seconds with a 2 s pause between runs. All test data, including the `.xlsx` workbooks, is
generated in code from a fixed seed.

### 10.3 Run it

The author's pattern: a throwaway `eclipse-temurin:25-jdk` container on `edge`, running as the admin user (often
`1000:1000` on a single-user VPS), with the API `.env` passed in, the source mounted read-only and a results folder
mounted, inside tmux.

1. **Create the results folder first, as your own user.** If Docker creates a missing bind-mount folder, it belongs
   to root, and the container user cannot write to it.

   ```bash
   mkdir -p ~/loadtest-results
   ```

2. Start tmux (see 3.5):

   ```bash
   tmux new-session -s work
   ```

3. Run the test:

   ```bash
   cd ~/stacks/<repo> && docker run --rm --network edge --user "$(id -u):$(id -g)" --env-file .env -e OUT=/results -v "$PWD/loadtest":/work:ro -v ~/loadtest-results:/results -w /tmp eclipse-temurin:25-jdk java /work/LoadTest.java
   ```

A full run takes about 5 minutes with the default `SECS=15`, or about 2.5 minutes with `-e QUICK=1`. Detach with
Ctrl+B then D, and come back with `tmux attach -t work`.

The load tester has to set the `Host` header itself. It enables that by setting
`jdk.httpclient.allowRestrictedHeaders=host` as the first statement of `main`. If sanity reports that the Host
header was not sent, add `-Djdk.httpclient.allowRestrictedHeaders=host` to the `java` command, before
`/work/LoadTest.java`.

### 10.4 Environment variables

| Variable | Default | Meaning |
| --- | --- | --- |
| `QR_PROXY_SECRET`, `XLSX_PROXY_SECRET`, `FUZZY_PROXY_SECRET` | none (required) | each API's secret. If one is missing, only its **name** is printed (exit 1) |
| `TARGET` | `http://foundry:8080` | base URL of the server |
| `QR_HOST`, `XLSX_HOST`, `FUZZY_HOST` | `qr.localhost`, `xlsx.localhost`, `fuzzy.localhost` | `Host` header per API. These are singular names, so the server's `*_HOSTS` lines in the same `.env` do not affect them |
| `SECS` | `15` (`6` with `QUICK=1`) | seconds per measured run, 1-3600 |
| `QUICK` | unset | `1` makes the default `SECS` 6 |
| `ROWS` | `2000` | data rows in the medium workbook, 1-50000 |
| `OUT` | `./results` | results folder; each run writes to `OUT/<UTC yyyyMMdd-HHmmss>/` |

Secrets are sent only in the proxy-secret header of their own API (never with `/health`), and are never printed or
written to the results.

### 10.5 Output

Each run writes two files to its own folder:

- **`summary.txt`** (also printed to stdout): a header (UTC start time, target, hosts, `SECS`, `ROWS`, JDK version,
  visible CPUs), sections `--- 0. Sanity` to `--- 4. Isolation` with one line per run, then `=== RESULT NOTES`.
- **`runs.csv`**: the same rows, plus the measured seconds of each run.

Both files are flushed after every run, so a crash keeps the partial result.

| Column | Meaning |
| --- | --- |
| `label`, `route`, `c`, `kind` | run id, route, concurrent workers, `clean` or `over` |
| `requests` | every finished attempt: all responses plus connection errors |
| `req/s` | `requests` per second. In over runs this is inflated by fast 503s |
| `ok_per_s` | **200 responses per second**: the capacity that did useful work |
| `200`, `503`, `other` | counts by status; the `other` breakdown looks like `403:2 500:1` |
| `errors` | connection errors and client timeouts (30 s) |
| `p50` `p95` `p99` `max` | latency in ms, **200 responses only**; `-` if there were none |

The result notes give four verdicts:

1. sanity OK or not;
2. any non-200 in clean runs, listed by run;
3. whether over runs failed **only** with 503 (yes or no, anything else listed);
4. QR isolation: **OK** if the p95 during the flood is at most `max(3 × alone p95, alone p95 + 50 ms)` and every QR
   request during the flood got a 200. Otherwise **NOT OK**, with the numbers.

| Exit code | Meaning |
| --- | --- |
| 0 | finished; read the result notes |
| 1 | configuration error (missing secret, bad value, results folder not writable) |
| 2 | sanity failed; no load was sent |
| 3 | crashed mid-run; the summary holds everything up to the crash |

### 10.6 Measured results (one run, one machine)

These numbers come from **one run on one machine** (the author's VPS, API container capped at 2 CPUs and 1 GB). They
are not benchmarks. Sanity passed: all 7 routes returned `200`.

Clean-run throughput, in **200 responses per second**, at concurrency equal to the API's permits unless noted:

| Route | 200/s | Concurrency and input |
| --- | ---: | --- |
| `/qr` | 1,705 | c=8 |
| `/code128` | 4,300 | c=8 |
| `/convert` | 306 | c=3, 2,000-row workbook |
| `/inspect` | 349 | c=3, 2,000-row workbook |
| `/similarity` | 16,208 | c=4 |
| `/match` | 1,381 | c=6, 500 choices |
| `/dedupe` | 230 | c=6, 200 items |

- **Over-limit runs** returned `503` as designed.
- **Isolation:** QR p95 was 4.0 ms alone and 32.3 ms while XLSX and Fuzzy were flooded, with zero QR failures.
  QR throughput fell from about 1,628 to about 662 per second. The limit was `max(3 × 4.0, 4.0 + 50)` = 54 ms, so the
  verdict was OK.
- **Container peak:** CPU 204.87% (cap: 2 CPUs), memory 818 MiB of
  1 GiB.

Honest caveats:

- A few rare `503`s appeared in four "clean" runs at exactly the permit count, for example 7 of 64,519 on
  `/code128` and 12 of 20,733 on `/match`. The cause is not proven.
- One connection error appeared in one over-limit run; its type is unknown.
- Large uploads and very long fuzzy strings were not tested.
- The load tester shared the host with the server, so the two competed for CPU.

### 10.7 From these numbers to the Monetize limits

- The free plan's rate limit is **60 requests per minute = 1 request per second per consumer**.
- The slowest clean route measured here, `/dedupe`, did about 230 per second. Even that route had room for many
  consumers each sending at the full rate limit at the same time.
- The hard quota of **500 requests per day** is about one request every three minutes on average. It protects the
  server from a free plan being used as unlimited bulk capacity.
- If your own run shows lower `ok_per_s` on clean runs, lower the limits to match. Read capacity from `ok_per_s` on
  the clean runs, never from `req/s` on the over runs.

---

## 11. Reference

The examples use the `*.localhost` hosts
and the port 8080 of a server you run yourself:

- On your PC: `mvn package`, then start the jar with your three secrets in the environment (JDK 21 or newer).
- On the VPS: from a container on `edge`, as in 7.6.

### 11.1 Repository layout

```text
README.md                this guide
pom.xml                  Maven build; Java 21 release; no dependencies in any scope
Dockerfile               build (Maven, JDK 25) → jlink runtime → non-root Ubuntu image
docker-compose.yaml      service "foundry" on the external network "edge"
LICENSE                  Apache License 2.0
.gitignore               includes .env
src/main/java/tech/apifoundry/
├── Main.java            wires and starts; --healthcheck mode
├── Server.java          HttpServer, Host router, lanes, admin server, metrics, shutdown
├── Template.java        abstract base class every API extends; the shared JSON code
├── QrBarcode.java       /qr, /code128
├── XlsxToJson.java      /convert, /inspect
└── FuzzyMatch.java      /similarity, /match, /dedupe
loadtest/LoadTest.java   the load tester (part 10)
```

There are no automated tests by design. Check a build by running it and calling each route with curl.

**Adding an API:** one new class that extends `Template`, plus **two edits in `Main.java`**: add the name to the
`KNOWN` list, and add a `case` to the `switch` that builds each API (see 6.5).

### 11.2 Local quick start (PC)

Requires a JDK 21 or newer and Maven.

```powershell
mvn package
$env:QR_PROXY_SECRET = 'dev-qr'; $env:XLSX_PROXY_SECRET = 'dev-xlsx'; $env:FUZZY_PROXY_SECRET = 'dev-fuzzy'
java -jar target/apifoundry.jar 8080
```

```bash
mvn package
export QR_PROXY_SECRET=dev-qr XLSX_PROXY_SECRET=dev-xlsx FUZZY_PROXY_SECRET=dev-fuzzy
java -jar target/apifoundry.jar 8080
```

These are throwaway test values for your own PC; never use them on a server. In the curl examples below, `<YOUR_SECRET>` stands for the matching one, for example `dev-qr`.

The port argument is optional (default 8080). `*.localhost` resolves to the loopback address in curl and in
browsers. If your client does not do that, call the server on your loopback address, port 8080, and add
`-H "Host: qr.localhost"`.

### 11.3 Authentication and health

- Every route except `GET /health` needs `X-RapidAPI-Proxy-Secret`, compared in constant time against that API's
  own secret. Wrong or missing: `403`. Secret not configured: `503 service not configured` (fail closed); `/health`
  still answers and the other APIs are unaffected.
- `GET /health` is open and returns `{"status":"UP","api":"qr","version":"0.1.0"}`.
- Paths match exactly: `/qr/` and `/qrx` are `404`.

### 11.4 QR + Code 128 (`qr.localhost`)

Maximum request body 8 KB.

**`GET|POST /qr`**: GET takes the text in `data`. POST takes the raw request body as the text (UTF-8); if the body
is empty it falls back to `data`.

| Parameter | Values | Default |
| --- | --- | --- |
| `data` | text to encode (GET, or POST with an empty body) | required |
| `format` | `png`, `svg`, `base64`, `matrix` | `png` |
| `ecc` | `L`, `M`, `Q`, `H` | `M` |
| `scale` | 1-64 pixels per module | 8 |
| `margin` | 0-32 modules (quiet zone) | 4 |
| `fg`, `bg` | 6-digit hex colour, optional `#` | `000000`, `ffffff` |

- QR versions 1-40 (ISO/IEC 18004). Too much data for the chosen ECC level gives `400`.
- For `png` and `base64`, the rendered image `(modules + 2 × margin) × scale` may be at most **2048 px**. `svg` and
  `matrix` have no pixel cap.
- Responses: `png` → `image/png`; `svg` → `image/svg+xml`;
  `base64` → `{"version","ecc","modules","pixels","mask","dataUri":"data:image/png;base64,..."}`;
  `matrix` → `{"version","ecc","modules","mask","rows":["0101...", ...]}`.

**`GET|POST /code128`**: the same `data` rule. ASCII 0-127 only, at most **80** characters. Code sets A/B/C are
chosen automatically (digit runs use set C).

| Parameter | Values | Default |
| --- | --- | --- |
| `format` | `png`, `svg`, `base64` | `png` |
| `scale` | 1-20 pixels per module | 2 |
| `height` | 5-2000 px bar height | `40 × scale` |
| `margin` | 0-50 modules (quiet zone) | 10 |
| `text` | `true` / `false`: draw the human-readable line | `true` |
| `textSize` | 6-200 px | `max(10, 7 × scale + 2)` |
| `fg`, `bg` | 6-digit hex colour, optional `#` | `000000`, `ffffff` |
| `rotate` | 0, 90, 180, 270 | 0 |

The image may be at most **2048 px** per side and **4,194,304 pixels** in total. The response header
`X-Encoded-Text` carries an ASCII-safe copy of the text. `base64` →
`{"type":"code128","text","width","height","dataUri"}`. Text in SVG output is XML-escaped.

```bash
curl -s -H "X-RapidAPI-Proxy-Secret: <YOUR_SECRET>" "http://qr.localhost:8080/qr?data=hello%20world&scale=10" -o qr.png
curl -s -H "X-RapidAPI-Proxy-Secret: <YOUR_SECRET>" -H "Content-Type: text/plain" --data-binary "a longer text that does not fit in a URL" "http://qr.localhost:8080/qr?format=svg" -o qr.svg
curl -s -H "X-RapidAPI-Proxy-Secret: <YOUR_SECRET>" "http://qr.localhost:8080/code128?data=ABC-12345678&scale=3" -o code128.png
```

### 11.5 XLSX to JSON (`xlsx.localhost`)

Maximum upload 5 MB; request timeout 15 s.

**`POST /convert`** and **`POST /inspect`**: send the `.xlsx` as the raw body, **or** as `multipart/form-data` (the
first file part is used). An empty body is `400`. Anything that is not a zip is `415`, and legacy `.xls` gets its
own `415` message.

| Parameter | Values | Default |
| --- | --- | --- |
| `sheet` | sheet name (case-insensitive), 1-based index, or `all` | `/convert`: first sheet; `/inspect`: all sheets |
| `header` | `true`: the first non-empty row holds the column names; `false`: `column1`, `column2`, ... | `true` |
| `orient` (`/convert`) | `records`, `rows`, `columns` | `records` |

An unknown sheet gives `400` listing the available names. Other parameters are ignored.

`/convert` output for one sheet (with `sheet=all`: an object keyed by sheet name, each holding this value):

```text
records: [{"id":"00042","date":"2026-11-13","amount":1250.5,"paid":true}, {"id":"00043","date":null,"amount":99,"paid":false}]
rows:    {"columns":["id","date","amount","paid"],"rows":[["00042","2026-11-13",1250.5,true], ...]}
columns: {"id":["00042","00043"],"date":["2026-11-13",null], ...}
```

Response headers: `X-Source-Format: xlsx`, `X-Row-Count`.

`/inspect` returns `{"format":"xlsx","sheetCount":1,"sheets":[{"name","hidden","rows","columns":[{"name","type","types","nulls","distinct"}, ...],"sample":[first 5 records]}]}`.
A column's `type` is `string`, `integer`, `number`, `boolean`, `date`, `datetime`, `empty`, or `mixed` when it holds
more than one of these (a column of integers and decimals is `mixed`).

**Cell rules**

- **Values only.** A formula cell returns its stored (cached) result; nothing is evaluated. Error cells return their
  text, such as `"#DIV/0!"`. A formula with no stored result is `null`.
- Numbers keep their exact text from the file, cleaned to 15 significant digits (`0.30000000000000004` becomes
  `0.3`). Text such as `00042` stays text.
- A numeric cell with a date format becomes `YYYY-MM-DD`, or `YYYY-MM-DDTHH:mm[:ss]` if it has a time part. A value
  below 1 in the 1900 date system is a time of day, `HH:mm[:ss]`. The 1904 date system is read correctly. `t="d"`
  cells (ISO date text) are returned as written.
- Empty and sparse cells are `null`. Merged cells: only the top-left value is stored, so the rest are `null`. Empty
  rows at the start and end are dropped. Hidden sheets are read and flagged `"hidden": true`.
- Rich-text strings: the text of all runs is joined; phonetic (`rPh`) text is ignored.

**Limits**

| Limit | Value | On breach |
| --- | --- | --- |
| Upload | 5 MB | 413 |
| Zip entries | 1,000; duplicate names rejected | 422 |
| Inflated size of all entries, counted while reading | 30 MB | 413 |
| Rows per sheet | 50,000 | 413 |
| Cells per sheet (rows × columns) | 500,000 | 413 |
| Column index | up to XFD (16,384 columns) | 422 |
| XML | any `<!DOCTYPE` or other `<!` declaration (comments and CDATA are fine) | 422 |

Only `xl/workbook.xml`, `xl/_rels/workbook.xml.rels`, `xl/sharedStrings.xml`, `xl/styles.xml` and
`xl/worksheets/sheet*.xml` are read. The XML tokenizer has no DTD support, so there is no XXE by construction.

```bash
curl -s -H "X-RapidAPI-Proxy-Secret: <YOUR_SECRET>" --data-binary @orders.xlsx "http://xlsx.localhost:8080/convert?orient=rows"
curl -s -H "X-RapidAPI-Proxy-Secret: <YOUR_SECRET>" -F "file=@orders.xlsx" "http://xlsx.localhost:8080/convert?sheet=all"
curl -s -H "X-RapidAPI-Proxy-Secret: <YOUR_SECRET>" --data-binary @orders.xlsx "http://xlsx.localhost:8080/inspect"
```

### 11.6 FuzzyMatch (`fuzzy.localhost`)

Maximum body 4 MB; request timeout 10 s.

**Normalisation** (`normalize`, default `true`): Unicode NFKD, accent marks removed, lower-case, everything that is
not a letter or digit becomes a space, trimmed.

**`GET|POST /similarity`**: every metric for one pair. GET: `a`, `b`, `normalize`. POST: `{"a","b","normalize"}`.
Each string may be at most 10,000 characters. `hamming` is `null` when the lengths differ, and `damerauLevenshtein`
is `null` when either string is longer than 2,000 characters. A full example response is in 9.4.

**`POST /match`**:

```json
{"query":"apple inc","choices":["Apple Inc.","Apple Computer","Pineapple"],"scorer":"wratio","limit":5,"threshold":0,"normalize":true}
```

`choices`: at most 20,000 strings, each at most 10,000 characters (longer → `400`). `limit`: 1-20,000;
`threshold`: 0-100. Response: `{"query","scorer","matches":[{"choice","score","index"}],"best","candidates"}`,
sorted by score, then by index.

**`POST /dedupe`**:

```json
{"items":["ACME Corp","Acme Corporation","acme corp.","Globex"],"threshold":90,"scorer":"tokenSortRatio","normalize":true}
```

`items`: at most 2,000 strings, each at most 10,000 characters. `threshold`: 1-100, default 90. Response:
`{"total","uniqueCount","duplicateCount","groups":[{"canonical","size","members":[{"index","value","score"}]}],"unique":[...]}`.

- Grouping is **transitive** (union-find): if A matches B and B matches C, all three are grouped together, even when
  A and C score below the threshold on their own.
- Matching works on **characters and words, not meaning**: "5 business days" and "7 business days" score 97.73 and
  merge, while "Money is returned to you in about a week." does not group with either.
- The cost grows with the square of the list size.

**Scorers:** `wratio`, `ratio`, `partialRatio`, `tokenSortRatio`, `tokenSetRatio`, `partialTokenRatio`,
`levenshtein`, `damerau`, `jaroWinkler`, `jaro`, `dice`, `jaccard`, `cosine`. Names are case-insensitive, and `_`
and `-` are ignored. Defaults: `/match` uses `wratio`, `/dedupe` uses `tokenSortRatio`. The `damerau` scorer accepts
strings of at most 2,000 characters (longer → `400`).

**Known limit:** `/similarity` gets slow on long, repetitive strings because of `partialRatio`: about 0.3 s at 500
characters, 1.8 s at 1,000, and a `503 request timed out` around 2,000. `/match` with `wratio` stays fast on long
strings.

```bash
curl -s -H "X-RapidAPI-Proxy-Secret: <YOUR_SECRET>" "http://fuzzy.localhost:8080/similarity?a=Jon%20Smith&b=John%20Smyth"
```

### 11.7 Errors

Every error is JSON: `{"error":"<message>","status":<code>}`. Every response carries `X-Request-Id`,
`X-Content-Type-Options: nosniff` and `Cache-Control: no-store`.

| Status | When |
| --- | --- |
| 400 | bad or missing parameter, malformed JSON, input that cannot be encoded; `Host` header missing |
| 403 | wrong or missing `X-RapidAPI-Proxy-Secret` |
| 404 | unknown host or path |
| 405 | known path, wrong method (with an `Allow` header) |
| 413 | body over the API's cap, or an XLSX row, cell or inflation limit exceeded |
| 415 | XLSX route given something that is not a zip (legacy `.xls` has its own message) |
| 422 | a zip that is not a valid workbook; XML with a DOCTYPE; duplicate or too many zip entries; cell beyond column XFD |
| 500 | unexpected error; the message is always `Internal Server Error` (details go to the log with the request id) |
| 503 | secret not configured; `server busy, retry shortly` or `request timed out` (both with `Retry-After: 1`) |

### 11.8 Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| first CLI argument / `APIFOUNDRY_PORT` | 8080 | public port (the argument wins) |
| `APIFOUNDRY_ADMIN_PORT` | 9090 | admin port: `/metrics`, `/health` |
| `APIFOUNDRY_APIS` | `qr,xlsx,fuzzy` | which APIs to start (an unknown name fails the start) |
| `APIFOUNDRY_TOPOLOGY` | `router` | `router` (one port, routed by Host) or `ports` (one server per API on port+1, port+2, ..., no Host check) |
| `APIFOUNDRY_FAST_THREADS` | `max(1, cores/2)` | FAST lane threads |
| `APIFOUNDRY_HEAVY_THREADS` | `cores` | HEAVY lane threads |
| `QR_PROXY_SECRET`, `XLSX_PROXY_SECRET`, `FUZZY_PROXY_SECRET` | none | one proxy secret per API |
| `QR_HOSTS`, `XLSX_HOSTS`, `FUZZY_HOSTS` | none: the API answers only on `<name>.localhost` (see 7.3) | comma-separated hostnames; `<name>.localhost` is always added |

Secrets belong only in the server's `.env`: never in the repository, the image or the logs. The start-up log shows
whether each secret is set, never its value.

### 11.9 Admin port, metrics and logs

The admin server on port 9090 is never published or routed publicly. It serves:

- `GET /health` → `{"status":"UP","apis":[...]}`
- `GET /metrics` → Prometheus text format: `apifoundry_requests_total{api,status}`,
  `apifoundry_rejected_total{api,reason}` (`busy`, `timeout`, `too_large`), `apifoundry_auth_failures_total{api}`,
  `apifoundry_request_ms_sum` / `apifoundry_request_count`, `apifoundry_lane_active` / `apifoundry_lane_queued{lane}`,
  `apifoundry_heap_used_bytes`, `apifoundry_uptime_seconds`.

`java -cp apifoundry.jar tech.apifoundry.Main --healthcheck` calls the admin `/health` and exits 0 or 1. Docker uses
it because the slim image has no curl.

Each request writes one line to stdout, in this form:
`<timestamp> req=<id> api=qr route=/qr status=200 ms=12 in=0 out=4512 lane=FAST`.
The query string, body and headers are never logged.

### 11.10 Troubleshooting

| Symptom | Cause and fix |
| --- | --- |
| Password login still works after editing `sshd_config` | A file in `/etc/ssh/sshd_config.d/` is read first and wins. `grep -rn PasswordAuthentication /etc/ssh/sshd_config.d/`, fix it, and check with `sudo sshd -T` (2.5) |
| SSH asks for a password although the key is installed | Loose permissions or wrong owner on `~/.ssh` (700) or `authorized_keys` (600) (3.2) |
| Locked out after `ufw enable` | `OpenSSH` was not allowed first. Use your provider's web console to run `sudo ufw allow OpenSSH` (2.6) |
| `fail2ban-client status sshd` says the jail does not exist | `[sshd]` needs `enabled = true` in `jail.local` (2.7) |
| `docker`: permission denied inside tmux | The tmux server predates your docker group membership. `sg docker -c "..."` or `tmux kill-server` (3.6) |
| `404 Unknown host` through the tunnel | `QR_HOSTS`, `XLSX_HOSTS`, `FUZZY_HOSTS` are not set to your public hostnames; without them an API answers only on `<name>.localhost` (7.3) |
| Cloudflare error page on a subdomain | Container not running; service URL uses `localhost` or an IP instead of `http://foundry:8080`; or a typo in the subdomain (5.4) |
| Marketplace health check fails | Browser Integrity Check on; `http://` instead of `https://`; no Variable name on the HTTP GET step (part 8) |
| `403` from every call | Wrong secret, or the container was not recreated after the `.env` change (7.7) |
| `503 service not configured` | That API's secret is missing from `.env` (7.5) |
| `503 server busy, retry shortly` | All permits are in use. Expected under load; retry after `Retry-After` (6.3) |
| Spec upload gives `504`, then "There is already a provisioning job running" | Do not click Save again. Delete the project and recreate it by import (9.2) |
| Import says "already created an api with the same name" | It may have worked. Check the project list, wait, refresh (9.2) |
| Console file upload fails | Put the file in the Body tab as form-data, not in Params (part 8, step 5) |
| Load test: "the Host header was not sent" | Add `-Djdk.httpclient.allowRestrictedHeaders=host` to the `java` command (10.3) |
| Load test cannot write results | Create the results folder as your own user before the run (10.3) |
| Load test exits 1 naming a variable | That secret is missing from the `--env-file` (10.4) |

### 11.11 Licence

Apache License 2.0; see [LICENSE](LICENSE).

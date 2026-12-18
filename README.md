# Boson Tools

Command line tools for [Boson](https://github.com/bosonnetwork):

| Tool | For |
|---|---|
| `boson-cli` | Users and developers: register with a super node, manage your profile, passphrase and devices, use the node's services - objects, the DHT, the proxy, TURN - open peer-to-peer TCP tunnels, and work with Boson keys offline |
| `boson-director-cli` | Operators: administer a super node through its Director's admin API - users, devices, plans and features, subscriptions, the blacklist and federation |
| `boson-node` | Node operators and developers: run a DHT node, write and check its configuration, and explore the network from an interactive shell |

They hold no protocol code of their own: the first two are built on the clients in
`boson-director-client` - and `boson-cli` also on `boson-ion-store-client`, `boson-higgs`,
`boson-active-proxy-client` and `boson-datachannel` - and `boson-node` on `boson-dht`. What they share - the root command wiring,
output, terminal, exit codes and error reporting - is in `boson-cli-common`, so every tool takes the
same global options and reports failures the same way.

`boson-cli` and `boson-director-cli` replace the earlier Rust tools of the same names, and
`boson-node` replaces `core/dht-runner`. The distribution is built from these three tools: the
bootstrap package runs a node through `NodeLauncher`, and its setup wizard is `boson-node setup`.

## Build

```sh
mvn package
```

Each module leaves a runnable tool in `target/dist`: `bin/boson-cli.sh`, `bin/boson-director-cli.sh` or
`bin/boson-node.sh`, and `lib/`. A `.cmd` launcher sits beside each `.sh` one, and is what the Windows
distribution ships. Either runs the JRE bundled beside it when there is one, then `$JAVA_HOME`, then
`java` on the `PATH`; Java 17 or later.

The `.sh` suffix keeps these distinct from the Rust tools of the same names while both are installed.
The packages link them into `/usr/bin` without it, so what an operator types stays `boson-node`,
`boson-cli` and `boson-director-cli`.

## Getting started

```sh
boson-cli config init --url https://node.example.com:9000
boson-cli identity create
boson-cli user register --name Alice --device-name "Alice's laptop"
boson-cli user show
```

`--device-name` registers this machine as the user's first device, creating its key. The node's services
are used as a device, so a user registered without one adds it later with
`boson-cli device add --name "Alice's laptop"`. Then nothing more is configured: the services are found
through the Director.

```sh
boson-cli ionstore put photo.jpg                  # prints the object's ions:// address
boson-cli ionstore get ions://<peer-id>/<object-id>
boson-cli dht store --key greeting.key --persistent "Hello"
boson-cli proxy start --upstream localhost:8080   # until Ctrl+C
```

On a super node, the setup wizard writes `boson-director-cli`'s configuration for the account that runs
it, so the admin tool works at once:

```sh
sudo -H boson-director-cli user list
```

## Configuration

Both tools read global settings from the top level of a YAML file.

```yaml
url: https://node.example.com:9000   # the Director
nodeId: 5vVHp...                     # optional: pins a self-signed certificate, and the token audience
resolve: 127.0.0.1                   # optional: connect here instead of looking up the URL host
identity: user.identity              # optional: the identity file, relative to this file
privateKey: 3Jx...                   # optional: the key itself, instead of an identity file
```

`boson-cli` also takes device settings and command defaults grouped by command name.

```yaml
deviceIdentity: device.identity      # optional: this machine's device key, relative to this file
devicePrivateKey: 3Jx...             # optional: the key itself, instead of a device identity file
userId: 5vVHp...                     # optional: the user a device acts for, without the user key here
proxy:
  upstream: 'localhost:8080'         # optional: what 'proxy start' exposes, [scheme://]host:port
  name-access: false                 # optional: ask for an https name as well
  announce: false                    # optional: announce the proxy's address on the DHT
tunnel:
  offer:
    peer: '<answerer-device-id>'
    direction: forward
    bind: '127.0.0.1:9001'
  answer:
    allow-peer: '<offerer-device-id>'
    allow-forward:
      - '127.0.0.1:8080'
    allow-reverse:
      - '127.0.0.1:0'
```

| | `boson-cli` | `boson-director-cli` |
|---|---|---|
| Configuration | `~/.config/boson/client/boson.yaml` | `~/.config/boson/director-cli.yaml` |
| Default identity | `user.identity` beside the configuration | `admin.identity` beside the configuration |
| Default device identity | `device.identity` beside the configuration | - |

On Windows, `~/.config` is `%APPDATA%`; elsewhere `$XDG_CONFIG_HOME` is honored.

Each setting comes from the first place that has it:

| Setting | Option | Environment |
|---|---|---|
| configuration file | `-c`, `--config` | `BOSON_CONFIG` |
| `url` | `-u`, `--url` | `BOSON_DIRECTOR_URL` |
| `nodeId` | `-n`, `--node-id` | `BOSON_NODE_ID` |
| `resolve` | `--resolve` | `BOSON_DIRECTOR_RESOLVE` |
| `identity` | `-i`, `--identity` | `BOSON_IDENTITY` |
| `privateKey` | - | `BOSON_PRIVATE_KEY` |
| `deviceIdentity` | `-d`, `--device-identity` | `BOSON_DEVICE_IDENTITY` |
| `devicePrivateKey` | - | `BOSON_DEVICE_PRIVATE_KEY` |
| `userId` | - | `BOSON_USER_ID` |
| `proxy.upstream`, `proxy.name-access`, `proxy.announce` | `proxy start --upstream`, `--[no-]name-access`, `--[no-]announce` | - |
| `tunnel.offer.peer`, `.direction`, `.bind`, `.target` | `tunnel --offer --peer`, `--forward` or `--reverse`, `--bind`, `--target` | - |
| `tunnel.answer.allow-peer`, `.allow-forward`, `.allow-reverse` | `tunnel --answer --allow-peer`, `--allow-forward`, `--allow-reverse` | - |

then the configuration file, then the default. `config show` shows the settings in effect and where
each comes from.

There are no settings for the services: the Director's node status names each service's peer id and
endpoint, and the tool uses what it reports.

`config init` creates a file with commented examples and refuses to replace an existing file.
`config set` and `config unset` take the paths
printed by `config show`. Use dots for nested fields, as in `config set proxy.upstream localhost:8080`.
Supply one argument per endpoint to replace a saved list, as in
`config set tunnel.answer.allow-forward 127.0.0.1:8080 '[::1]:8080'`. The editor preserves surrounding
comments and other settings. The CLI refuses private keys on the command line, where the shell would
keep them in its history. An identity file holds a Base58 64-byte private key on one line. The tools
create identity files readable by their owner only, refuse to overwrite them, and warn when one is
readable by others.

## Commands

Most commands follow `<tool> <group> <verb>`, with the same verbs throughout: `list`, `show`, `add`,
`update`, `remove`, and a plain name where the effect differs (`deactivate`, `cancel`, `grant-admin`).
`--help` works at every level, and `help <command>` too.

`boson-cli`:

```
user register | show | update | avatar get | avatar set | passphrase set | passphrase change | passphrase clear
device list | add | remove
ionstore put | get | list | show | remove
dht id | find node | find value | find peer | store | announce
dht value list | show | remove
dht peer list | show | remove
proxy start
tunnel (--offer | --answer)
send --peer <device-id> <file>
receive --from <device-id> [-o <file>]
node id | status
config init | show | set | unset
identity create | import | show
util keygen | check-key | public-key | sign | hex-to-base58 | base58-to-hex
```

- `ionstore` (alias `ion`) is the Ion Store. An object is named by its id on your super node, or by its
  `ions://<peer-id>/<object-id>` address on any node, which the node fetches for you. `put --encrypt`
  encrypts here with a new key that is printed, and `get --key` decrypts; `get` writes to a file named
  after the object unless `--output` names one (`-` for standard output), and needs no account.
  Aliases: `upload`, `download`, `delete`.
- `dht` (alias `higgs`) is the DHT, through the node's web gateway, as this machine's device. A mutable
  value or a peer is named by the key file that signs it (`--key`, created if missing): running the same
  command again updates it with the next sequence number. `announce` without `--key` announces this
  device. `--persistent` has the gateway keep it announced; `dht value` and `dht peer` list and remove
  what it keeps. On `dht find value <id>` and `dht value show <id>`, add `--decode cbor` or
  `--decode json` to see the decoded data alongside the original. Use `--decode card` or
  `--decode credential` to read a CBOR-encoded Boson Card or Credential and check its signature.
  With `--json`, the result includes `decoded` and, for these signed objects, `genuine`. For a card
  containing credentials, `embeddedCredential` maps each credential ID to its signature result.
  Decoding leaves the bytes written by `--output` unchanged.
- `proxy start` runs the Active Proxy client in the foreground until Ctrl+C, exposing a service on this
  machine at an address of the super node. One runs per device. With `--json` it prints one JSON event
  per line (`connected`, `disconnected`).

### Peer-to-peer TCP tunnels

Register each participant as a device and exchange the device IDs printed by `boson-cli dht id`.
The answering device starts first.

```sh
# Answerer with a service on loopback port 8080
boson-cli tunnel --answer --allow-peer "$OFFERER_ID" --allow-forward 127.0.0.1:8080

# Offerer opens local loopback port 9001 to the allowed service
boson-cli tunnel --offer --peer "$ANSWERER_ID" --forward --bind 127.0.0.1:9001
```

Select `--offer` or `--answer` on each run. With saved defaults, these are the only flags you need.
A `--reverse` offer requires a local target and asks the answering
device to listen. `--bind` selects the listener address on the listening side. Use port `0` to
request an ephemeral port. The command prints the actual bound endpoint when the tunnel connects.

The answerer can repeat `--allow-forward` and `--allow-reverse` to allow exact endpoints. An offer
that omits a remote endpoint uses the first rule for its direction. CLI endpoint rules replace the
saved list for that direction. Saved rules apply to the configured `allow-peer`. With no endpoint rules,
the answerer prompts for each request from the allowed peer. Provide preset endpoint rules in scripts and
with `--json`, which emits one `waiting`, `connected`, or `closed` event per line. Stop either side
with Ctrl+C. Use separate device identities for processes that need concurrent Gateway subscriptions.

Each side uses its own super node's TURN service when available. If TURN is absent, the command
warns and tries host candidates. Platform packages include the BosonIce and BosonQuiche libraries.
For a portable installation, supply matching libraries through `-Dboson.ice.library=<path>` and
`-Dboson.quiche.library=<path>` in `JAVA_OPTS`.

### Peer-to-peer file transfer

Exchange the registered device IDs from `boson-cli dht id`. The sender can start first and wait for
the receiving device to answer.

```sh
boson-cli send --peer "$RECEIVER_ID" ./report.pdf
boson-cli receive --from "$SENDER_ID"
```

`receive` saves one file in the current directory with its original filename. Use `-o` to choose a
different path and `--overwrite` to replace an existing file after verification. `send` reports
success once the receiver verifies and saves the file. `--wait <seconds>` controls how long either
side waits for a connection (120 seconds by default). Both use the same Gateway subscriptions, TURN
discovery, and native libraries as `tunnel`. Use separate device identities to run these commands
concurrently.

`boson-director-cli`:

```
user list | show | add | update | remove | grant-admin | revoke-admin | enroll-admin
device list | show | add | remove
plan list | show | add | update | activate | deactivate
feature list | show | add | update | remove
subscription list | show | active | add | update | cancel
blacklist list | show | add | update | remove
federation node list | show | admit | suspend | propose | remove | describe | health
federation host list
federation service list
federation proposal list | show | accept | decline | remove
node id | status
config ... | identity ...
```

List commands show one page (`--page`, `--page-size`) or everything (`--all`), and say how to get the
next page.

Federation node lists and details show the relationship's origin: `admin` for an operator's decision,
`protocol` for an agreement by proposal, or `auto` for a proposal made on demand by the node. Node
JSON includes `origin`, with `null` when it is absent. `federation node show` distinguishes admitted,
pending and refused admission. Its `Sending to it` field describes the current outbound policy:
allowed, held or refused. An allowed policy does not confirm that any message was sent or delivered.
`federation node describe` and `federation service list` show what the remote node publishes in its
signed descriptor.

```sh
boson-director-cli federation node list
boson-director-cli federation node show <node-id>
boson-director-cli federation proposal list --role answer --status pending
```

`federation node list`, `federation node health` and `federation proposal list` accept
`--node <node-id>` to select an exact remote node ID. This is separate from the global `--node-id`,
which identifies the Director being administered. IDs accept Base58, `0x`-prefixed hex or
`did:boson:` format. Proposal node, role and status filters are combined. Filters apply on the server
before counting and pagination, including every page fetched by `--all`; reading these lists starts
no discovery or verification.

`federation host list` shows local descriptor-check observations by destination: verified, failed
and non-federating node counts, plus the last check time. IPv4 addresses are separate; IPv6 addresses
are grouped by /64, independently of the HTTP rate-limit prefix setting. Counts describe distinct
node IDs and can overlap when a failed refresh coexists with a retained verified descriptor; do not
sum the columns into a distinct-node total. Failed checks do not imply malicious behavior. These
bounded observations are kept in memory and start empty after a restart; reading them starts no
remote lookups.

Use `--host <text>` for a case-insensitive literal substring of the displayed host key; blank text
means all hosts. `--host unresolved` selects checks without a known host, displayed as "Unresolved
host" and represented by `"host": null` in JSON. This text filter does not perform DNS, regular
expression or CIDR lookups. Host lists support the same pagination options and `--json`.

```sh
boson-director-cli federation node list --node <remote-node-id>
boson-director-cli federation node health --node <remote-node-id>
boson-director-cli federation proposal list --node <remote-node-id> --role answer --status pending --all
boson-director-cli federation host list --host 192.0.2. --all
boson-director-cli federation host list --host unresolved --json
```

`federation proposal remove <proposal-id>` (alias `withdraw`) withdraws a pending outgoing offer,
retaining it in history, or deletes a finished proposal. A pending incoming proposal must be accepted
or declined. Both command names have the same behavior. Success says "withdrawn or removed" because
the API does not distinguish these outcomes in its response. Its JSON result is
`{"id":7,"processed":true}`; this replaces the earlier `removed` flag, which incorrectly implied
that the history entry was always deleted.

`user enroll-admin` makes the user of a Boson Identity app an administrator, by QR code: it shows a code
that holds no credential (`boson:enroll:1:...`), the first app to scan it shows a number, and typing that
number approves. The user gets an account if it has none. Run it on the node's console, as root or as an
administrator; `--public-url` names the Director's address when phones reach it at another one.

`boson-node`:

```
run                      Run a node in the foreground
shell                    Explore the DHT from an interactive shell
setup                    Configure a packaged bootstrap node
cache                    Show the routing table a node saved, without starting it
id                       Show the id of a configured node
config init | show | check
```

Inside the shell: `id`, `bootstrap`, `find node|value|peer`, `store value`, `announce peer`,
`routing` (the table now) and `cache` (the saved one), `storage values|value|peers|peer`, `keygen`,
`stop`, and `exit`.

`boson-node` is configured by a node's own `node.yaml`, not by the `boson.yaml` above: without
`--config` it uses the first of `./node.yaml`, the user's `boson/node.yaml` and the system's
`boson/node.yaml` that exists. `config init` writes one with a new identity, and `config check` reads
it the way a node does and says what is wrong with it.

## Output, errors and scripting

- Results go to standard output; progress and warnings to standard error. `--json` prints results as
  JSON, with stable field names.
- Errors say what went wrong and, when there is one, how to fix it. `--verbose` adds the details and the
  clients' logging.
- Commands that remove something ask for confirmation on a terminal; in a script, pass `--yes`.
- Passphrases and private keys are never taken as arguments. They are asked for without echo on a
  terminal, or read one per line from standard input:

  ```sh
  printf '%s\n' "$PASSPHRASE" | boson-director-cli user add 5vVHp... --name Bob
  ```

| Exit code | Meaning |
|---|---|
| 0 | Success |
| 1 | The command failed |
| 2 | Invalid command line |
| 3 | Missing or invalid configuration or identity |
| 4 | Not found |
| 5 | Not authorized: identity, passphrase or permission |
| 6 | Already exists |
| 7 | Super node or service unreachable, busy or failing |

## Coming from the Rust tools

| Rust | Java |
|---|---|
| `boson-cli keygen` | `boson-cli util keygen` |
| `boson-cli keychk --ed25519 --private-key KEY` | `boson-cli util check-key --private KEY` |
| `boson-cli sktopk --ed25519 KEY` | `boson-cli util public-key KEY` |
| `boson-cli sign NONCE` | `boson-cli util sign NONCE` |
| `boson-cli hextob58` / `b58tohex` | `boson-cli util hex-to-base58` / `base58-to-hex` |
| `boson-director-cli -k KEY` | `privateKey` in the configuration, `BOSON_PRIVATE_KEY`, or an identity file |
| `rootUserKey` in `director-cli.yaml` | `privateKey` |
| `BOSON_SUPER_NODE_ID` | `BOSON_NODE_ID` |
| `user add --id ID --password P` | `user add ID` (the passphrase is asked for) |
| `device add --user U --device D` | `device add U D` |
| `plan remove` | `plan deactivate` |
| `subscription remove` | `subscription cancel` |
| `blacklist add --node ID` / `--host H` | `blacklist add ID` / `blacklist add H` |
| `federation node-list` / `service-list` / `proposal-list` | `federation node list` / `service list` / `proposal list` |
| interactive pager | `--page`, `--page-size`, `--all` |

`boson-cli util sign` reads the identity from `~/.config/boson/client/user.identity`, where the Rust tool
read `~/.config/boson/user.identity`; pass `--identity` to use another file.

## Testing

```sh
mvn test
```

The tests run the commands against a stub that answers for the Director and for the services it
reports. The end-to-end tests of the clients the tools are
built on are maintained with the Director.

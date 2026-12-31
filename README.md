# presto-os

The base system for a Presto phone: a Pixel 9 Pro used as a kiosk. It shows only
its own screens, for the lights (through Home Assistant) and music (Spotify) of a
room. It is built on GrapheneOS and belongs to a server of your own.

Four repos make a working installation:

| Repo | What | Checked out at |
|---|---|---|
| `presto-os` | the system: this repo | `aosp/vendor/presto-os` |
| `presto-controls` | the phone's screens | `aosp/vendor/presto-controls` |
| `presto-controls-server` | the server and its admin page | `presto-controls-server` |
| `presto-shared` | certificates and code for servers | `presto-shared` |

This is an independent project. It is not made, supported or endorsed by
GrapheneOS, Google, Spotify or Home Assistant.

The Spotify part is for personal, non-commercial use only, as
[Spotify's terms](https://developer.spotify.com/terms) require.

## In this repo

- `config/presto.mk` includes the standard `vendor/presto-controls/config/product.mk` when present.
- `apps/System`: the system app: kiosk lock, Wi-Fi and approval screen,
  identity key, status, system updates, cell radio off, low-battery shutdown.
- `api`: the versioned interface to the controls app.
- `patches/`: changes to GrapheneOS's own repos. Run
  `scripts/apply-patches.sh` after every sync to a new tag.
- `scripts/build.sh NUMBER [ota]`: development build.
- `scripts/release.sh NUMBER`: production build, signed with your keys.
- `tests/run.sh`: tests that need no phone.

## Where things are

The scripts find each other by where they are: all repos next to each other, and the
Android source as `aosp` among them, with this repo as `aosp/vendor/presto-os`. If the
source is on another disk, put a link named `aosp` there, or set `AOSP`. Optional
settings of the scripts: `AOSP`, `PKI` (private keys, default `pki/presto` next to the
repos) and `BUILD_BOX` (the distrobox that builds the servers, default `android-build`).

## First build

You need a Pixel 9 Pro (`caiman`; no other model is supported), a Linux PC that can
build Android, and `distrobox` with an Ubuntu container called `android-build`.

1. Get the source of GrapheneOS `2026121000` into `aosp`, with the vendor files for
   `caiman`, as <https://grapheneos.org/build> describes. The patches here are made
   for that release; another one may need changes to them.
2. Check out the four repos as in the table above, then apply the patches:
   `aosp/vendor/presto-os/scripts/apply-patches.sh`
3. In `presto-shared`, build `presto-pki` (its README).
4. `scripts/dev-keys.sh` makes the certificates of a test server on this PC.
5. In the container: `scripts/build.sh 2026010101` makes a development build. Its test
   server is described in `presto-controls-server`.

For phones in use, make a production build with keys of your own, as below.
Installing one wipes the phone.

## An installation of its own

These repos hold no certificates, keys or addresses. Every installation makes its own:

1. `presto-shared`: build `presto-pki` (its README).
2. `scripts/new-site.sh` makes `presto-site/site.conf` next to the source tree. Fill in
   the server's address and the phones' time zone and run it again: it makes the
   certificates and the system signing keys, with the private halves in your
   password manager, and writes the public files.
3. Commit `presto-site`. The release script reads only the public root certificate
   and `server.mk` from that site. For a different location, set `SITES` to the
   path of a single site repository. Production releases require both
   `vendor/presto-os` and `vendor/presto-controls`.

## The server's address

Entered on the setup screen after the Wi-Fi, with the build's address
(from `presto-site`) filled in. The phone asks that server first and keeps
the address only if its certificate comes from our root, which is in the build. It
can be corrected until the server has approved the phone, never afterwards. It is
kept in `/data/data/org.presto.system/files/server.json`: `{"server": "https://…"}`;
`scripts/dev-server.sh` writes that file on a development phone.

## License

Released into the public domain under the Unlicense: see `LICENSE`.
This does not cover `patches/`: those files follow the license of the code they change.

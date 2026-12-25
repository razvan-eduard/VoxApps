# Shipped schemas

Every JSON in an app's folder here is copied into that app's assets at build time **and** served from
this repository at runtime, so the same file is both what an app ships with and what it can be
corrected by.

    commander/   read by vox-commander
    expenses/    read by vox-expenses
    shared/      for a file that more than one app reads; it holds none, and no build copies it

The folder is the list: each build of an app copies `<its own>/*.json` and the signed `manifest.json`
(`copyShippedSchemas`, a `Sync` that runs in every build), and no build script names individual files.
Dropping a file into an app's folder ships it, and removing it takes it out of the assets; moving it
between folders changes which app ships it.

An app fetches each file from `<repo>/main/remote-schemas/<folder>/<file>` and compares it by hash
with the copy that it downloaded before, not with the one in its assets. A copy that differs, or the first
one, is written to the app's `filesDir` where it still parses and holds what the app can take, and
becomes the source of truth until the user switches the repository off. One on which the app's own
registry fails, such as an engine that is `null`, is refused — see `RemoteSchema` in
`:core:services`.

**Editing a file here is not enough.** These are adopted unattended at launch and they say where
requests go, so an app refuses a changed schema from this repository unless its hash appears in
`manifest.json` and that manifest is signed. Signing happens on a developer machine — `./scripts/vox schemas sign` — because the key is
deliberately kept out of GitHub, where the release keystore already lives. `verify-schemas.yml`
checks the result on every push to `main` touching this folder, and fails if the manifest and the
schemas disagree. An unsigned change is not dangerous — it simply never
reaches anyone.

The manifest also carries a `serial`, and an app refuses one lower than the last it accepted. A
valid signature does not make a manifest *current*: without that counter, anyone able to serve these
files could replay an old, genuinely signed manifest and walk every install back to an earlier
schema — one naming an endpoint since abandoned, say — with every signature checking out.

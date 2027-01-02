# Flatpak packaging

| Path | What it is |
|------|------------|
| `flathub/` | Everything that goes into the Flathub repository, as is: manifest, `maven-sources.json`, desktop file, metainfo. |
| `update-flathub.sh`, `maven-sources.py` | Regenerate `flathub/maven-sources.json`. |
| `org.gitember.Gitember.yml` | Local `.flatpak` bundle made by `ge-lin-installer.sh` from the jpackage app image (with AOT cache). Not for Flathub. |

## How the Flathub build works

Flathub builds from source on its own servers, without network access during the build:

- `git` is compiled from its release tarball (worktree commands use the git command line, and the runtime has none).
- Gitember is compiled with Maven from the release tag, offline, against the artifacts listed in `maven-sources.json`.
- The Java runtime is a `jlink` image from `org.freedesktop.Sdk.Extension.openjdk25`.
- No AOT cache: the launcher uses the same JVM options as the other installers, minus `-XX:AOTCache`.

## Test locally (Linux)

```bash
cd inst/flatpak/flathub
flatpak install --user flathub org.flatpak.Builder
flatpak run --command=flathub-build org.flatpak.Builder --install org.gitember.Gitember.yml
flatpak run org.gitember.Gitember

flatpak run --command=flatpak-builder-lint org.flatpak.Builder manifest org.gitember.Gitember.yml
flatpak run --command=flatpak-builder-lint org.flatpak.Builder repo repo
```

## First submission

1. Fork <https://github.com/flathub/flathub> (untick "copy the master branch only").
2. `git clone --branch=new-pr git@github.com:<you>/flathub.git && cd flathub && git checkout -b org.gitember.Gitember`
3. Copy the four files from `flathub/` into the root of that checkout, commit, push.
4. Open a pull request against the **`new-pr`** base branch, titled `Add org.gitember.Gitember`, and go through the checklist in the PR template.
5. Once accepted, Flathub creates `flathub/org.gitember.Gitember`; later updates are pull requests there.
6. Verify the app in the Flathub developer portal: it asks for a token file at
   `https://gitember.org/.well-known/org.flathub.VerifiedApps.txt`.

Read <https://docs.flathub.org/docs/for-app-authors/requirements> before opening the pull request.

## New release

1. Tag the release and push the tag.
2. In `flathub/org.gitember.Gitember.yml` set `tag:` and `commit:` of the `gitember` module.
3. Add a `<release>` to `flathub/org.gitember.Gitember.metainfo.xml`.
4. If `pom.xml` changed since the last release (dependencies or plugins): `inst/flatpak/update-flathub.sh`.
5. Copy the changed files to the Flathub repository as a pull request.

## Sandbox notes

- X11 only (XWayland on Wayland): the JDK has no Wayland toolkit.
- `--filesystem=home`: repositories, `~/.ssh`, `~/.gitconfig`, `~/.gnupg`, settings in `~/.gitember`.
  Repositories outside the home folder need `flatpak override --user --filesystem=/path org.gitember.Gitember`.
- "Open terminal" finds no terminal emulator inside the sandbox.
- An Ollama server on the host is reachable on localhost; an Ollama binary installed on the host is not visible.

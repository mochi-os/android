# Makefile for the Mochi Android client
# Copyright © 2026 Mochisoft OÜ
# SPDX-License-Identifier: AGPL-3.0-only
# This file is part of Mochi, licensed under the GNU AGPL v3 with the
# Mochi Application Interface Exception - see license.txt and license-exception.md.

# mochiVersion is the single source of truth — declared in app/build.gradle.kts,
# where versionCode and versionName both read it. Read it here too so
# versions.json always matches the APK. Bump it there before `make release`.
# Match the declaration, not versionName: versionName is no longer a literal,
# and a grep for it returns empty, which ships mochi-.apk and a versions.json
# with no version in it. Digits and dots alone, read once, and handed to the
# sub-makes: the value is pasted into commands run with the release keys and
# the SSH agent, and `snapshot` and `release-publish` refuse any other.
version := $(shell sed -n 's/^val mochiVersion = "\([0-9][0-9.]*\)"$$/\1/p' app/build.gradle.kts 2>/dev/null)

# The release's own tree: the working tree's files as `snapshot` records them,
# exported beside the build sandbox's caches, where no other build sees it, and
# built there with a Gradle home only release builds write
# (BWRAP_GRADLE=release) and an empty Android home. Every other Android build
# writes this checkout's build outputs and the sandbox's lasting Gradle home,
# where an init script, a patched Gradle or a lint rule jar would run in this
# build and be signed into its APK. A tree already exported for the same files
# and version is built again as it is, so a build cut off part-way carries on
# where it stopped; the release removes it once the APK is staged.
tree = $(HOME)/.cache/bwrap/android-release

# What `snapshot` found the release built from: the commit it pinned, and the
# files that differ from HEAD beyond the mochiVersion bump. In this user's
# runtime directory, which no sandboxed build sees, and kept after the release
# for its report.
record = $(or $(XDG_RUNTIME_DIR),/run/user/$(shell id -u))/mochi-android-release.txt

# The release APK `assembleRelease` produces: unsigned, as the build sandbox
# shows gradle no keystore.
unsigned = $(tree)/app/build/outputs/apk/release/app-release-unsigned.apk

# The signed APK, made by `sign` in a directory of its own outside the checkout
# and private to this user. The build sandbox has its own /run, so nothing a
# sandboxed build runs, this one or another session's, can replace the APK
# between its signing and its staging.
signed = $(or $(XDG_RUNTIME_DIR),/run/user/$(shell id -u))/mochi-android-release
apk = $(signed)/app-release.apk

# The release keystore's path, key alias and passwords, read by `sign` alone
# and kept out of ~/.gradle/gradle.properties, which every gradle run reads:
# gradle never sees them. `make release properties=<path>` names another file.
properties = $(HOME)/.config/mochi/android-signing.properties

# SHA-256 digest of the release certificate every published APK carries. An
# APK signed by any other cannot update an installed client, so `sign` refuses
# one.
certificate = 16df6a4b9522923cca3b06ce0dffdb377a59d38a9ea8cb50d60c51ca5b89dc8b

# The SDK's zipalign and apksigner, from its newest build-tools.
sdk = $(or $(ANDROID_HOME),$(ANDROID_SDK_ROOT),/opt/android-sdk)
tools = $(patsubst %/apksigner,%,$(lastword $(sort $(wildcard $(sdk)/build-tools/*/apksigner))))

# The umbrella's build sandbox and heavy-job door, by absolute path: the
# release builds in its own tree.
sandbox = $(abspath ../../claude/scripts/sandbox)
heavy = $(abspath ../../claude/scripts/heavy.py)

# Published packages tree in the umbrella repo (../../ = ~/mochi). Clients poll
# this app's subdirectory for mochi.apk + versions.json.
packages = ../../packages/android

# Generation time stamped into the manifest, and the release key that signs it:
# the same key the server manifests carry, so one pinned public key verifies
# every channel. Kept outside the checkout, as core's Makefile keeps it;
# `make release key=<path>` names another.
generated := $(shell date +%s)
key = $(HOME)/.config/mochi/update-signing.key

.PHONY: all apk clean locales release release-publish sign snapshot verification

all: apk

# The release build runs in one Gradle JVM, with Kotlin compiled inside it and
# three workers. A cold build peaks at 9.3 GB of its own memory, at R8 and
# packaging, so give it an 11 GB limit. With the defaults in gradle.properties
# it starts a 4 GB Gradle daemon and a 4 GB Kotlin daemon, lint and R8 add their
# workers on top, and the build was killed at 10 GB.
bounded = --no-daemon --max-workers=3 -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx6g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8"

# Every module's preBuild depends on the root checkLocaleCompleteness task, so
# this fails on an incomplete string catalogue rather than shipping one. `make
# locales` runs the same check alone.
#
# Built in the release's own tree (above), in the build sandbox, which hides
# the home directory: gradle, its plugins and this repository's gradlew run
# without the release keystore and its passwords, the update signing key and
# the SSH agent. Finding no keystore, gradle leaves the APK unsigned, and
# `sign` signs it outside. heavy.py holds the build to its 11 GB, in line with
# every session's heavy jobs, and timeout to an hour, counted from the start
# of the build rather than of the wait. It reads no input: timeout runs it in
# the background of the terminal, where a read of the keyboard stops it, and
# timeout with it, for good.
apk: snapshot
	@source=$$(git rev-parse --verify -q "refs/releases/$(version)^{tree}") || \
	    { echo ">>> refs/releases/$(version) names no tree to build: not releasing"; exit 1; }; \
	stamp="$$source $(version)"; \
	if [ "$$(cat $(tree).source 2>/dev/null)" != "$$stamp" ]; then \
	    chmod -R u+rwx $(tree) 2>/dev/null; rm -rf $(tree) $(tree).source $(tree).tar && mkdir -p $(tree) && \
	    git archive --format=tar -o $(tree).tar "$$source" && tar -x -f $(tree).tar -C $(tree) && rm -f $(tree).tar && \
	    grep -qx 'val mochiVersion = "$(version)"' $(tree)/app/build.gradle.kts && \
	    echo "$$stamp" > $(tree).source || \
	    { echo ">>> tree $$source could not be exported to $(tree) at version $(version)"; exit 1; }; \
	fi
	cd $(tree) && BWRAP_GRADLE=release python3 $(heavy) 11 --name android-release -- timeout 3600 $(sandbox) ./gradlew $(bounded) :app:assembleRelease </dev/null

# Align and sign the APK `apk` built, outside the sandbox, with the SDK's own
# zipalign and apksigner and the release keystore: the key and the signature
# scheme (v2 alone) gradle used for every earlier release, so an installed
# client takes the update. The passwords reach apksigner in its environment,
# never on a command line.
sign: apk
	@test -x "$(tools)/zipalign" && test -x "$(tools)/apksigner" || \
	    { echo ">>> no build-tools with zipalign and apksigner under $(sdk)"; exit 1; }
	rm -rf $(signed)
	mkdir -m 700 $(signed)
	$(tools)/zipalign -f -P 16 4 $(unsigned) $(signed)/aligned.apk
	property() { sed -n "s/^[[:space:]]*$$1[[:space:]]*[=:][[:space:]]*//p" $(properties) | tail -n 1; }; \
	store=$$(property MOCHI_RELEASE_STORE_FILE); name=$$(property MOCHI_RELEASE_KEY_ALIAS); \
	MOCHI_RELEASE_STORE_PASSWORD=$$(property MOCHI_RELEASE_STORE_PASSWORD); \
	MOCHI_RELEASE_KEY_PASSWORD=$$(property MOCHI_RELEASE_KEY_PASSWORD); \
	export MOCHI_RELEASE_STORE_PASSWORD MOCHI_RELEASE_KEY_PASSWORD; \
	test -f "$$store" && test -n "$$name" && test -n "$$MOCHI_RELEASE_STORE_PASSWORD" && test -n "$$MOCHI_RELEASE_KEY_PASSWORD" || \
	    { echo ">>> $(properties) names no release keystore, key alias and passwords"; exit 1; }; \
	$(tools)/apksigner sign --ks "$$store" --ks-key-alias "$$name" \
	    --ks-pass env:MOCHI_RELEASE_STORE_PASSWORD --key-pass env:MOCHI_RELEASE_KEY_PASSWORD \
	    --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled false --v4-signing-enabled false \
	    --out $(apk) $(signed)/aligned.apk
	rm -f $(signed)/aligned.apk
	@digest=$$($(tools)/apksigner verify --print-certs $(apk) | sed -n 's/^Signer #1 certificate SHA-256 digest: //p'); \
	    test "$$digest" = "$(certificate)" || \
	    { echo ">>> $(apk) is signed by '$$digest', not the release certificate $(certificate)"; exit 1; }

# A release is built from the working tree, as core's is: committed or not,
# tracked or new, every file .gitignore does not name. The tree is written to
# git as a commit on HEAD (HEAD itself when nothing differs) and pinned under
# refs/releases/<version>, so `git show refs/releases/<version>` gives what
# shipped and gc keeps it. It is written through a copy of the index, so only
# changed files are hashed and the checkout's own index is left as it was. The
# copy keeps the index's time: git rereads an entry no older than its index, and
# a copy stamped now would let a same-size edit made in that second pass as HEAD's.
# Every file that differs from HEAD beyond the mochiVersion bump ships with no
# commit describing it, so the record names each one; `release` prints the
# record again once gradle's output is past.
snapshot:
	@case "$(version)" in "" | *[!0-9.]*) echo ">>> app/build.gradle.kts declares no mochiVersion of digits and dots: not releasing"; exit 1;; esac
	@scratch=$$(mktemp -d) && trap 'rm -rf "$$scratch"' EXIT && \
	cp -p "$$(git rev-parse --git-path index)" "$$scratch/index" && \
	GIT_INDEX_FILE="$$scratch/index" git add -A && \
	source=$$(GIT_INDEX_FILE="$$scratch/index" git write-tree) && head=$$(git rev-parse --verify HEAD) || \
	    { echo ">>> the working tree could not be recorded: not releasing"; exit 1; }; \
	if [ "$$source" = "$$(git rev-parse "$$head^{tree}")" ]; then \
	    pinned=$$head; state="clean at $$(git rev-parse --short=12 $$head) (refs/releases/$(version))"; \
	else \
	    pinned=$$(git commit-tree "$$source" -p "$$head" -m "Android release $(version), built from the working tree") || \
	        { echo ">>> the working tree could not be recorded: not releasing"; exit 1; }; \
	    state="dirty, built from $$(git rev-parse --short=12 $$pinned) (HEAD $$(git rev-parse --short=12 $$head); git show refs/releases/$(version) for what shipped)"; \
	fi; \
	git update-ref refs/releases/$(version) "$$pinned" || exit 1; \
	changes=$$(git diff --name-status --no-renames "$$head" "$$pinned"); \
	if ! git diff -U0 "$$head" "$$pinned" -- app/build.gradle.kts | grep -E '^[-+]' | grep -vE '^(\+\+\+|---) ' | grep -qvE '^[-+]val mochiVersion = "[0-9.]+"$$'; then \
	    changes=$$(printf '%s\n' "$$changes" | grep -v '^M	app/build.gradle.kts$$'); fi; \
	{ echo ">>> tree: $$state"; \
	  if [ -n "$$changes" ]; then \
	      echo ">>> WARNING: uncommitted changes beyond the version bump will ship with no commit describing them:"; \
	      printf '%s\n' "$$changes" | sed 's/^/>>>     /'; fi; } | tee $(record)

# The portable form of the catalogue gate: no JVM, no Android SDK, no CI service.
# Same script the gradle task and the lint workflow call, so there is one set of
# rules and one place to change them.
locales:
	python3 tools/check-locales.py --discover . --strict

# Gradle checks every artefact it fetches - libraries, plugins, the Kotlin
# compiler, lint - against its SHA-256 in gradle/verification-metadata.xml, so
# one replaced on a repository fails the build rather than being compiled into
# a signed release. After changing a version in gradle/libs.versions.toml, run
# this to add the new artefacts' checksums, over every task the release, CI and
# the screenshots build run, and read the new entries in the file's diff
# before committing it. Entries for versions no longer used are harmless. A
# -sources or -javadoc jar an IDE fetches is trusted without one.
#
# It runs in an empty Gradle home made for the run, in one invocation that
# must finish. Gradle records an artefact only when it reads it, and a warm
# home answers from its cache without reading the files a cold build fetches
# (a BOM's .module beside its .pom, the plugin version conflict resolution
# replaces), so a run against a warm home - or a second run after one that
# failed part-way - leaves those out, and every build in a new home (CI, a
# release machine) then fails to configure. gradle/verification.gradle makes
# the test tasks resolve their classpaths without running a test, and lint
# runs its analysis only, so neither a failing test nor a lint finding can
# end the run early. It runs in the build sandbox, which makes that empty home
# for the run (BWRAP_GRADLE=fresh) and removes it after: what it fetches is new
# and not yet checked, so it never runs where the developer's keys are.
verification:
	BWRAP_GRADLE=fresh python3 $(heavy) 7 --name android-verification -- timeout 3600 $(sandbox) ./gradlew --write-verification-metadata sha256 --init-script gradle/verification.gradle help :app:assembleDebug :app:assembleRelease testDebugUnitTest lintAnalyzeDebug </dev/null

# Gradle's clean removes each project's build directory and nothing else, so
# this removes them itself: run straight from this directory, ./gradlew clean
# would run gradlew and its wrapper jar unconfined, files any sandboxed Android
# build can rewrite. find does not follow a link a build put in place of a
# module or its build directory, and rm removes a directory without following
# the links inside it. rm runs in the directory find found each one in
# (-execdir), handed its last name alone, so a module a build swaps for a link
# once find has passed it cannot lead rm to a build directory elsewhere.
clean:
	find . -maxdepth 3 \( -path ./build -o -path ./lib/build -o -path ./app/build -o -path './apps/*/build' \) -type d -prune -execdir rm -rf -- {} +

# --------------------------------------------------------------------------
# Release
# --------------------------------------------------------------------------

# Record the working tree, build the APK from it in the sandbox and sign it
# outside, stage it into the published packages tree with a matching
# versions.json, then publish to yuzu, and print the record once more. Target
# the root@yuzu SSH alias with its pinned key - NOT packages.mochi-os.org,
# whose address has moved between hosts and presents a host key that fails
# strict checking.
release:
	$(MAKE) --no-print-directory sign version=$(version)
	mkdir -p $(packages)
	# The version-stamped name must be immutable: the updater resumes a partial
	# download with a Range request, so appending a new APK's tail onto the
	# previous one's partial splices a corrupt file of exactly the expected length.
	# The stable name is a relative symlink to it, naming a file in this same
	# directory - the server opens it through os.Root and refuses a link that
	# leaves the tree.
	rm -f $(packages)/mochi-*.apk $(packages)/mochi-*.apk.gz
	cp $(apk) $(packages)/mochi-$(version).apk
	ln -sfn mochi-$(version).apk $(packages)/mochi.apk
	# A gzipped copy beside it, which the server sends a download that asks for
	# gzip and no range: half the bytes, since the translation table is stored
	# uncompressed in the APK. It carries the APK's modification time, by which
	# the server knows it is a copy of that file and not of an older one.
	gzip -9 -n -c $(packages)/mochi-$(version).apk > $(packages)/mochi-$(version).apk.gz
	touch -r $(packages)/mochi-$(version).apk $(packages)/mochi-$(version).apk.gz
	ln -sfn mochi-$(version).apk.gz $(packages)/mochi.apk.gz
	@sha=`sha256sum $(apk) | cut -d' ' -f1`; size=`wc -c < $(apk) | tr -d ' '`; \
	  printf '{"generated": %s, "platform": "android", "tracks": {"production": "%s"}, "releases": {"%s": {"file": "mochi-%s.apk", "size": %s, "sha256": "%s"}}}\n' \
	  '$(generated)' '$(version)' '$(version)' '$(version)' "$$size" "$$sha" > $(packages)/versions.json
	# Signed like the server manifests: a client can then refuse a manifest the
	# package host did not get from a release. The script checks each signature
	# against the key the server pins before it replaces the old one.
	../../core/build/scripts/sign-manifest $(key) $(packages)/versions.json
	rm -rf $(signed)
	chmod -R u+rwx $(tree) 2>/dev/null; rm -rf $(tree) $(tree).source
	$(MAKE) --no-print-directory release-publish version=$(version)
	@cat $(record)

# The package host's copy of the tree. A variable so the tests can point the
# upload at a local directory.
remote = root@yuzu:/srv/packages/android

# Publish the staged tree, which is this release's alone: core's release leaves
# android/ out of its upload. Two passes: rsync creates a symlink up front but
# transfers its target minutes later, so a single pass leaves the download URL
# pointing at nothing for the whole upload; the second repoints the link. The
# third, once the links name the new APK, removes from the host the APKs the
# staging above deleted here, and nothing else in its directory. A tree without
# this release's APK is refused first: the third pass would delete every APK on
# the host.
release-publish:
	@case "$(version)" in "" | *[!0-9.]*) echo ">>> no version of digits and dots to publish"; exit 1;; esac
	@test -f $(packages)/mochi-$(version).apk && test -f $(packages)/mochi-$(version).apk.gz || \
	    { echo ">>> $(packages) holds no mochi-$(version).apk and .apk.gz: not publishing"; exit 1; }
	rsync -av --exclude=/mochi.apk --exclude=/mochi.apk.gz $(packages)/ $(remote)/
	rsync -av $(packages)/ $(remote)/
	rsync -av --delete-after --include='mochi-*.apk' --include='mochi-*.apk.gz' --exclude='*' $(packages)/ $(remote)/

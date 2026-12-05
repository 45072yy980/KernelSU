# DikSU Zygisk engine — upstream provenance

This directory is DikSU's built-in Zygisk engine. It is an adaptation of
FinaSU's FolkZygisk, which is itself an adaptation of ReZygisk. Upstream source
and contributor notices are retained verbatim; nothing here is Zygisk Next.

Nothing in this directory claims authorship of the upstream engine. DikSU
changes are listed at the bottom of this file.

## Pinned sources

- ReZygisk: https://github.com/PerformanC/ReZygisk
  commit `5b0a02bd92b42382c1ffb42b555df54968c802dd`.
  Imported loader, zygiskd, common.mk, LICENSE and NOTICE.
- CSOLoader: https://github.com/ThePedroo/CSOLoader
  commit `3762c529854666df067c29d0102e6baf5b5af2ab`.
  Vendored under loader/src/external/csoloader with its AGPLv3 LICENSE.
- PLTI: https://github.com/PerformanC/PLTI
  commit `3e7cc55d321e905df92ecba5fffc457b290468b0`.
  Vendored under loader/src/external/plti with its BSD-3-Clause LICENSE.
  Some source comments additionally attribute AGPL code to CSOLoader.
- FinaSU: https://github.com/LyraVoid/FinaSU
  Reference for the built-in-engine integration (`userspace/folkzygisk`,
  `userspace/ksud/src/zygisk.rs`). DikSU does not reuse FinaSU's application
  identity, package name or trademarks.

Original authors include The PerformanC Organization and ThePedroo; see
individual source headers and the upstream repositories for contributions.
No copyright notices have been replaced with DikSU attribution.

## Retained license terms

ReZygisk's LICENSE contains GPLv3 while NOTICE says AGPLv3-or-later.
Both files are preserved verbatim, not silently rewritten. CSOLoader is AGPLv3.
Do not advertise the combined engine as GPL-only. DikSU retains both license
texts and all original notices; release approval does not rewrite upstream terms
or claim that the discrepancy was resolved by upstream. Binary releases must
provide matching modified source, vendored dependencies and build instructions.

Because the combined engine is AGPL, DikSU's repository root license is
AGPL-3.0-or-later as well. See `../../THIRD_PARTY.md`.

## External provider recognition

Provider recognition uses module IDs, not display names. Zygisk Next,
NeoZygisk and NyaZygisk share `zygisksu`; ReZygisk uses `rezygisk`, OnyxZygisk
uses `onyxzygisk`, ShirokoZygisk uses `shirokozygisk`, and YukiZygisk uses
`yukizygisk`. BreZygisk builds under ReZygisk's `rezygisk` ID and also
recognises its legacy `brezygisk` module directory. No code from those projects
is imported by this integration.

An active external provider wins: `post_fs_data` reads the provider set before
touching the boot guard and returns early, so yielding consumes no startup
attempt and cannot latch startup protection. The next-boot configuration is
left untouched, so removing the external provider lets the built-in engine
resume on the following boot without re-enabling anything.

## Native build

```sh
make -C userspace/diksu-zygisk BUILD_TYPE=release ARCHS=arm64-v8a \
  NDK_PATH="$ANDROID_HOME/ndk/29.0.14206865"
```

Output: `build/stage/release/arm64-v8a/{bin,lib64}`. Each ABI is staged
separately; packaging compatible 32-bit companions is an explicit later step,
not inferred from the host CPU. Override NDK_PATH to an installed Android NDK.

## ksud asset packaging

`package.py` validates and combines arm64-v8a/armeabi-v7a for aarch64, or
x86_64/x86 for x86_64. It preserves the notices and refuses existing
destinations. No RISC-V engine exists; never package a different architecture
as a substitute.

```sh
python3 userspace/diksu-zygisk/package.py \
  --stage userspace/diksu-zygisk/build/stage/release \
  --target aarch64 --assets userspace/ksud/bin/aarch64
```

Generated packages are ignored by git and embedded by RustEmbed when prepared.
Generic asset extraction skips this directory; it must not overwrite a live
engine. The Manager installs a missing engine before enabling it.

## Explicit engine installation

`ksud zygisk install-engine` installs a complete embedded ABI pair and license
texts into immutable SHA-256-addressed `diksu-zygisk-versions` directories. It
checks existing contents and atomically switches the `diksu-zygisk` symlink
only after installation and SELinux labeling. Older versions are retained;
there is no automatic garbage collection or legacy-directory replacement.
Installation is refused while a validated monitor is alive or startup was
attempted this boot, since running daemons resolve libraries through the engine
path. It does not change provider selection or launch injection.

## DikSU modifications

Relative to FinaSU's FolkZygisk:

- Renamed the path header to `include/diksu_zygisk_paths.h`, all macros to the
  `DIKSU_ZYGISK_*` prefix, and the engine directory to
  `/data/adb/ksu/bin/diksu-zygisk`.
- `package.py` stages into `diksu-zygisk/` under the ABI asset directory.
- `zygiskd/src/root_impl/kernelsu.c` manager package list is set to this
  project's manager package (`me.diksu.ultra`).
- Removed FinaSU's module.prop rewriting (the built-in engine installs no
  module).
- Engine version strings read `DikSUZygisk-<version>`.

Retained from FinaSU:

- Monitor atomically publishes a mode-0600 schema-v1 `state.json` with boot ID,
  monitor PID/start ticks, readiness and per-ABI daemon/zygote identity plus
  injection acknowledgements.
- The monitor holds a lifetime flock and does not inherit it across exec.
- Runtime artifacts are cleared at startup while preserving and checking the
  monitor lock inode.
- Daemons no longer implicitly disable kernel_umount; ownership is queried per
  specialization.

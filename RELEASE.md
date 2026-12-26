MSD-KSU 2.9-ksu1 is a KernelSU-compatible fork of [MSD by chenxiaolong](https://github.com/chenxiaolong/MSD), based on upstream version 2.9.

## Changes

- Device switches take effect immediately. The separate "Apply settings" step is gone, and the switches always show the actual USB state.
- Each device shows its image name, type, and size. Missing images are pointed out.
- The active USB gadget functions moved to the debug section. Long press the version number to show it.
- Include all changes from upstream MSD 2.6 to 2.9.
- Releases are now numbered `<upstream version>-ksu<revision>`, so they can no longer be confused with upstream releases. This release replaces MSD-KSU 2.6, which was unrelated to upstream's 2.6.

Every change to the shared devices briefly reconnects USB. Eject the drives on the computer first.

## Installation

Download **MSD-KSU-2.9-ksu1-release.zip** and install it through KernelSU Manager, then reboot. MSD-KSU 2.6 can be updated directly from KernelSU Manager.

For a new installation, follow the [setup guide](https://github.com/HiFiPhile/MSD/blob/v2.9-ksu1/README.md#kernelsu-setup): install Hybrid Mount, set `com.chiller3.msd` to OverlayFS, and disable module unmounting globally or for MSD, your launcher, and Settings. SELinux Hide can remain enabled; SELinux must remain enforcing.

This release has a different APK signing key from upstream MSD and CI debug builds. Back up any needed settings before switching from one of those.

## Verification

The module contains native binaries for arm64-v8a, armeabi-v7a, and x86_64. Check its ZIP against `SHA256SUMS`. The bundled release APK is signed; its signer certificate SHA-256 is:

```text
3ef014bc33fa327835b5d664f3adea5f10d221d3121b891d07e7709c6aaabe99
```

The public certificate is attached. The ZIP has a checksum; it does not have a separate detached signature.

# OpenBubbles Wear

Wear OS companion for OpenBubbles. This repository builds the watch app and its shared protocol only; it does not build or patch a phone APK. The phone-side Morphe patch lives in the [mrcool-patches repository](https://github.com/MrCool-888/mrcool-patches).

OpenBubbles Wear is an independent project and is not affiliated with or endorsed by Apple Inc. iMessage is a trademark of Apple Inc.

The watch package identity is `com.openbubbles.messaging`. Keep it and its release signing key aligned with the phone patch so the Wear Data Layer can authenticate the companion.

## Native RCS

OpenBubbles Wear 3.3.0-dev.4 reads RCS, SMS and MMS conversations through OpenBubbles on your phone. Install the matching patched OpenBubbles build 20002309 with the updated **Wear companion bridge**. The original v1.13.0-dev.7 bridge predates this support.

Set up RCS in OpenBubbles on your phone. Under **Settings → Morphe patches**, enable **Wear companion bridge**, then sync on the watch. You can read and send messages in OpenBubbles Wear without opening Google Messages on the watch. The phone handles delivery.

When the same people have both an RCS thread and an iMessage thread, the inbox shows iMessage. The phone compares the complete participant lists regardless of order. With Contacts access, the phone can also match an iMessage email and an RCS number saved on the same contact. Sync the watch after updating both apps to refresh cached group details. Both message histories are preserved. You can also archive a conversation directly from its details in OpenBubbles on your phone and restore it in **Settings → Morphe patches → Archived chats**. Chats archived in Google Messages disappear from the watch after OpenBubbles refreshes its linked inbox and the watch syncs. The composer shows the service for the selected thread. OpenBubbles on the phone chooses the service for new recipients and handles any fallback. Tapbacks, quoted replies and Unsend remain iMessage features on the watch.

## Message actions

With a matching phone bridge build, hold an iMessage bubble for quick reactions or Reply. Your reactions are highlighted; select the same reaction again to remove it. Swipe an incoming bubble left or an outgoing bubble right to reply. Replies show their quoted original and reply count.

With the updated phone bridge, tap a photo collection and use **Previous** and **Next** to browse it. The watch requests each photo as you open it.

With phone patches **v1.3.3-dev.1** or newer, the hold menu also offers **Unsend** for your own iMessages within two minutes. The phone validates the target and confirms the action before the watch replaces the bubble with “Message unsent.” Older recipient software may still retain a message. Unsend needs a connected phone and an enabled Wear bridge.

Groups without a custom picture use a cluster of member contact or shared profile photos, with individual initials when a photo is unavailable. The home screen keeps the Messages heading’s text size with less surrounding space.

In watch Settings, use **Swipe to reply** to choose between swiping toward the edge or the center. The choice applies immediately.

The bottom **Send message** button starts an ordinary message. Reaction notifications follow the existing phone and watch notification settings.

## Build and test

Use JDK 17 and an Android SDK with platform 35 installed. `local.properties` is machine-specific and is not checked in.

```powershell
.\gradlew.bat :protocol:test :wear:testDebugUnitTest
.\gradlew.bat :wear:lintRelease :wear:assembleDebug
```

The default CI builds and uploads an unsigned debug APK. A signed release build is available only through a manual workflow run using the existing `KEYSTORE_PROPERTIES` and `RELEASE_KEYSTORE` repository secrets. Those secrets must represent the same key already used by the phone patch; do not generate or substitute a signing key for an update.

The `testnotifier` module is a local test utility for producing sample OpenBubbles notifications. It is not part of the watch APK or CI release artifact.

See [architecture and split maintenance](docs/ARCHITECTURE.md), [testing and release](docs/TESTING.md), and [historical 3.0.0 validation](docs/HISTORICAL-VALIDATION-3.0.0.md).

OpenBubbles Wear is an independent project and is not affiliated with OpenBubbles.

## License

OpenBubbles Wear is licensed under the [GNU General Public License v3.0](LICENSE). Third-party files retain their existing license notices.

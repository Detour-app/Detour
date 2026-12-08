import SwiftUI
import DetourShared

/// The active convoy's membership, resolved from `ConvoysStore` — positions
/// and votes carry an id and no handle now (#133), so this is what turns one
/// back into the name to draw. Mirrors Android's `activeConvoyMembers` in
/// MapScreen.kt (`convoysState.convoys.firstOrNull { it.id == activeConvoyId
/// }?.members.orEmpty()`). One instance shared between `MapScreen` and
/// `ConvoyBar` (passed in, not re-created) so the two don't each hold their
/// own redundant subscription to the same store.
@MainActor
final class ActiveConvoyMembersModel: ObservableObject {
    @Published private(set) var convoys: [DetourShared.Group] = []

    private let watcher = FeatureFlows.shared.convoys()

    init() {
        convoys = watcher.value.convoys
        watcher.watch { [weak self] in self?.convoys = self?.watcher.value.convoys ?? [] }
    }

    deinit { watcher.cancel() }

    /// The members of [convoyId], or empty for `nil` (no convoy joined) or an
    /// id this device's own convoy list doesn't (yet) know.
    func members(of convoyId: String?) -> [GroupMember] {
        guard let convoyId else { return [] }
        return convoys.first { $0.id == convoyId }?.members ?? []
    }
}

/// The live convoy strip: who is on the map right now and who is talking.
///
/// No talk button: push-to-talk is Opus over binary frames now, which this
/// client does not speak (the iOS half is parked). It does not opt into voice
/// on `join`, so the relay sends it no voice and no `ptt_*` frames, and
/// `talking` stays empty here until it does.
///
/// Shown only while a convoy is joined. Joining and leaving are membership
/// operations and live on the Friends screen with the rest of them; this is the
/// part you need while riding.
struct ConvoyBar: View {

    @ObservedObject private var live = ConvoyLiveClient.shared
    @ObservedObject var members: ActiveConvoyMembersModel

    var body: some View {
        if live.activeConvoyId != nil {
            HStack(spacing: 12) {
                Circle()
                    .fill(live.connected ? .green : .orange)
                    .frame(width: 8, height: 8)

                if live.peers.isEmpty {
                    Text(live.connected ? "Nobody else here yet" : "Connecting…")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            // `live.peers`' keys are the peer's account id, not
                            // their handle (#133) — FriendPosition itself
                            // carries no handle at all any more, so the name
                            // to draw comes from convoy membership instead,
                            // one id lookup at a time. Sorted by the resolved
                            // handle, matching what used to sort by
                            // `.username` directly.
                            ForEach(live.peers.keys.sorted(by: { handle(for: $0) < handle(for: $1) }),
                                    id: \.self) { riderId in
                                Text(handle(for: riderId))
                                    .font(.caption)
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                    .background(
                                        Capsule().fill(
                                            live.talking.contains(riderId)
                                                ? Color.accentColor.opacity(0.3)
                                                : Color.secondary.opacity(0.15)))
                            }
                        }
                    }
                }

                Spacer(minLength: 0)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(.regularMaterial, in: Capsule())
        }
    }

    /// The handle to draw for a peer id, from the active convoy's own
    /// membership — `GroupsKt.handleFor` is `List<GroupMember>.handleFor`
    /// (Groups.kt), an extension on a generic stdlib collection rather than on
    /// one of this module's own classes, so Kotlin/Native's Objective-C
    /// export lands it on the file's `...Kt` facade instead of as a member —
    /// same shape as `CircleEventsKt.placeEventFromRelayFrame` elsewhere in
    /// this app. `""` for an id membership doesn't (yet) know, same as
    /// everywhere else `handleFor` is used. `riderId` is passed straight
    /// through, not wrapped in a `RiderId` — that type has no Swift-visible
    /// spelling to construct one with; `handleFor`'s `riderId:` parameter
    /// already takes the plain `String` Kotlin lowers a value-class
    /// parameter to (see FlowWatcher.kt's "Model properties..." section).
    private func handle(for riderId: String) -> String {
        GroupsKt.handleFor(members.members(of: live.activeConvoyId), riderId: riderId)
    }
}

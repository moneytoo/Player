package com.brouken.player;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;

import java.util.ArrayList;
import java.util.List;

class ForcedTracksPlayer extends ForwardingPlayer {

    ForcedTracksPlayer(final Player player) {
        super(player);
    }

    @Override
    public Tracks getCurrentTracks() {
        final List<Tracks.Group> groups = new ArrayList<>();
        for (final Tracks.Group group : super.getCurrentTracks().getGroups()) {
            groups.add(group.getType() == C.TRACK_TYPE_TEXT ? withoutForcedFlag(group) : group);
        }
        return new Tracks(groups);
    }

    @Override
    public void setTrackSelectionParameters(final TrackSelectionParameters parameters) {
        final TrackSelectionParameters.Builder builder = parameters.ignoredTextSelectionFlags == ~C.SELECTION_FLAG_FORCED
                ? getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                : parameters.buildUpon();
        for (final TrackSelectionOverride override : parameters.overrides.values()) {
            for (final Tracks.Group group : super.getCurrentTracks().getGroups()) {
                if (group.getMediaTrackGroup().id.equals(override.mediaTrackGroup.id)) {
                    builder.setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), override.trackIndices));
                }
            }
        }
        super.setTrackSelectionParameters(builder.build());
    }

    private static Tracks.Group withoutForcedFlag(final Tracks.Group group) {
        final Format[] formats = new Format[group.length];
        final @C.FormatSupport int[] support = new int[group.length];
        final boolean[] selected = new boolean[group.length];
        for (int i = 0; i < group.length; i++) {
            final Format format = group.getTrackFormat(i);
            formats[i] = format.buildUpon().setSelectionFlags(format.selectionFlags & ~C.SELECTION_FLAG_FORCED).build();
            support[i] = group.getTrackSupport(i);
            selected[i] = group.isTrackSelected(i);
        }
        return new Tracks.Group(new TrackGroup(group.getMediaTrackGroup().id, formats), group.isAdaptiveSupported(), support, selected);
    }
}

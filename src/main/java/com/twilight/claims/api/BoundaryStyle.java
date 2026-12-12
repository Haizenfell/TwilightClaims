package com.twilight.claims.api;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;

import java.util.Locale;

/** Immutable, canonical block states used by client-side boundary markers. */
public record BoundaryStyle(String corner, String edge, String selectedCorner,
                            String errorCorner, String errorEdge) {
    public BoundaryStyle {
        corner = blockData(corner);
        edge = blockData(edge);
        selectedCorner = blockData(selectedCorner);
        errorCorner = blockData(errorCorner);
        errorEdge = blockData(errorEdge);
    }

    public BoundaryStyle(String corner, String edge) {
        this(corner, edge, corner, corner, edge);
    }

    public BoundaryStyle(Material corner, Material edge, Material selectedCorner,
                         Material errorCorner, Material errorEdge) {
        this(corner.name(), edge.name(), selectedCorner.name(), errorCorner.name(), errorEdge.name());
    }

    public BoundaryStyle(Material corner, Material edge) {
        this(corner, edge, corner, corner, edge);
    }

    /** Accepts material names or Minecraft block-state syntax; invoke on the server thread. */
    public static String blockData(String value) {
        if (value == null) throw new IllegalArgumentException("Boundary block data is required");
        String state = value.strip().toLowerCase(Locale.ROOT);
        if (state.isEmpty() || state.length() > 512) {
            throw new IllegalArgumentException("Boundary block data must contain 1–512 characters");
        }
        BlockData data = Bukkit.createBlockData(state);
        Material material = data.getMaterial();
        if (!material.isBlock() || material.isAir()) {
            throw new IllegalArgumentException("Boundary block data must describe a non-air block: " + value);
        }
        return data.getAsString();
    }
}

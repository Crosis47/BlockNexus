package com.example.blocknexus;

import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.block.custom.CustomBlockData;
import org.geysermc.geyser.api.block.custom.component.CustomBlockComponents;
import org.geysermc.geyser.api.block.custom.component.GeometryComponent;
import org.geysermc.geyser.api.block.custom.component.MaterialInstance;
import org.geysermc.geyser.api.block.custom.component.PlacementConditions;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineCustomBlocksEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineCustomItemsEvent;
import org.geysermc.geyser.api.item.custom.v2.CustomItemBedrockOptions;
import org.geysermc.geyser.api.item.custom.v2.CustomItemDefinition;
import org.geysermc.geyser.api.item.custom.v2.component.ItemDataComponent;
import org.geysermc.geyser.api.item.custom.v2.component.geyser.GeyserBlockPlacer;
import org.geysermc.geyser.api.item.custom.v2.component.geyser.GeyserItemDataComponents;
import org.geysermc.geyser.api.item.custom.v2.component.java.JavaItemDataComponents;
import org.geysermc.geyser.api.predicate.item.ItemMatchPredicate;
import org.geysermc.geyser.api.util.Identifier;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;

final class BedrockBlockVisual {
    private BedrockBlockVisual() {}

    static Runnable register(NexusPlugin plugin, String attunedMarker) throws ReflectiveOperationException {
        // No world block carries this tag. The preview cube is never a valid placement.
        var support = new LinkedHashMap<String, PlacementConditions.BlockFilterType>();
        support.put("q.any_tag('blocknexus:render_only_support')", PlacementConditions.BlockFilterType.TAG);
        var placementFilter = new PlacementConditions(EnumSet.allOf(PlacementConditions.Face.class), support);
        var cube = CustomBlockData.builder()
            .name("block_nexus_visual")
            .includedInCreativeInventory(false)
            .components(CustomBlockComponents.builder()
                .geometry(GeometryComponent.builder().identifier("minecraft:geometry.full_block").build())
                .materialInstance("*", material("block_nexus_side"))
                .materialInstance("up", material("block_nexus_face"))
                .materialInstance("down", material("block_nexus_face"))
                .placementFilter(List.of(placementFilter))
                .build())
            .build();

        var personal = itemVisual("blocknexus:nexus_block", cube, null);
        var personalAttuned = itemVisual("blocknexus:nexus_block_attuned", cube, attunedMarker);
        var legacy = itemVisual("blocknexus:legacy_nexus_block", cube, null);
        var linked = itemVisual("blocknexus:linked_nexus_block", cube, null);
        var linkedAttuned = itemVisual("blocknexus:linked_nexus_block_attuned", cube, attunedMarker);
        var knowledgeBook = Identifier.of("minecraft:knowledge_book");
        var book = Identifier.of("minecraft:book");
        var recoveryCompass = Identifier.of("minecraft:recovery_compass");
        var events = GeyserApi.api().eventBus();
        var owner = EventRegistrar.of(plugin);
        try {
            events.subscribe(owner, GeyserDefineCustomBlocksEvent.class, event -> event.register(cube));
            events.subscribe(owner, GeyserDefineCustomItemsEvent.class, event -> {
                event.register(recoveryCompass, personal);
                event.register(recoveryCompass, personalAttuned);
                event.register(knowledgeBook, legacy);
                event.register(book, linked);
                event.register(book, linkedAttuned);
                plugin.getLogger().info("Registered the native Bedrock Block Nexus model for current and legacy items.");
            });
            return () -> events.unregisterAll(owner);
        } catch (RuntimeException | LinkageError failure) {
            events.unregisterAll(owner);
            throw failure;
        }
    }

    private static CustomItemDefinition itemVisual(String identifier, CustomBlockData cube, String attunedMarker)
        throws ReflectiveOperationException {
        var item = CustomItemDefinition.builder(Identifier.of(identifier), Identifier.of("blocknexus:nexus"))
            .displayName("Block Nexus")
            .bedrockOptions(CustomItemBedrockOptions.builder().displayHandheld(false));
        if (attunedMarker != null) {
            item.predicate(ItemMatchPredicate.customModelData(0, attunedMarker));
            item.component(JavaItemDataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        // Geyser exposes the block visual through its native builder.
        var blockVisual = item.getClass().getMethod("geyserComponent", ItemDataComponent.class, Object.class);
        blockVisual.invoke(item, GeyserItemDataComponents.BLOCK_PLACER,
            GeyserBlockPlacer.of(Identifier.of(cube.identifier()), true));
        return item.build();
    }

    private static MaterialInstance material(String texture) {
        return MaterialInstance.builder().texture(texture).renderMethod("opaque").faceDimming(true).build();
    }
}

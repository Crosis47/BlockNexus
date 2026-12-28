import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.cloudburstmc.math.vector.Vector3i;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.event.session.DisconnectedEvent;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.factory.ClientNetworkSessionFactory;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.data.game.ClientCommand;
import org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PlayerAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ContainerAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ContainerActionType;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.DropItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.MoveToHotbarAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ShiftClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.CreativeGrabAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.HashedStack;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerCombatKillPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerPositionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerSetContentPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerSetSlotPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundOpenScreenPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundSoundPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.title.ClientboundSetActionBarTextPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundClientCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundPlayerLoadedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundContainerClickPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundPickItemFromBlockPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundPickItemFromEntityPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundSetCreativeModeSlotPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.ServerboundAcceptTeleportationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPlayerActionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundUseItemOnPacket;
import org.geysermc.geyser.platform.spigot.shaded.net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

public final class ProbeClient {
    public static void main(String[] args) throws Exception {
        var done = new CountDownLatch(1);
        var session = ClientNetworkSessionFactory.factory()
            .setAddress("127.0.0.1", Integer.parseInt(args[0]))
            .setProtocol(new MinecraftProtocol(args.length > 1 ? args[1] : "NexusProbe")).create();
        var gestures = new CreativeGestures();
        var crafts = new CraftGestures();
        var placement = new PlacementGestures();
        var feedback = new FeedbackPackets();
        session.addListener(new SessionAdapter() {
            @Override
            public void packetReceived(Session session, Packet packet) {
                if (packet instanceof ClientboundPlayerPositionPacket position) {
                    var point = position.getPosition();
                    session.send(new ServerboundAcceptTeleportationPacket(position.getId(),
                        point.getX(), point.getY(), point.getZ(), position.getYRot(), position.getXRot()));
                    session.send(ServerboundPlayerLoadedPacket.INSTANCE);
                } else if (packet instanceof ClientboundPlayerCombatKillPacket) {
                    session.send(new ServerboundClientCommandPacket(ClientCommand.PERFORM_RESPAWN));
                } else if (packet instanceof ClientboundSystemChatPacket chat) {
                    String message = PlainTextComponentSerializer.plainText().serialize(chat.getContent());
                    if (message.startsWith("Nexus pick probe ")) {
                        String[] target = message.substring("Nexus pick probe ".length()).split(" ");
                        if (target[0].equals("entity")) {
                            session.send(new ServerboundPickItemFromEntityPacket(Integer.parseInt(target[1]), false));
                        } else {
                            var pos = Vector3i.from(Integer.parseInt(target[1]), Integer.parseInt(target[2]), Integer.parseInt(target[3]));
                            session.send(new ServerboundPickItemFromBlockPacket(pos, false));
                        }
                    }
                    if (message.endsWith("for Basalt. Open Node Networking → Invitations.")) {
                        System.out.println("NEXUS_BASALT_INVITATION");
                    }
                    if (message.startsWith("Open or exit")) {
                        System.out.println("NEXUS_INSTRUCTIONS_FALLBACK");
                    }
                    if (message.startsWith("Available: ")) {
                        System.out.println("NEXUS_RECOVERY_LIST " + message.substring("Available: ".length()));
                    } else if (message.equals("No hidden stock is available to recover in this Nexus.")) {
                        System.out.println("NEXUS_RECOVERY_LIST_EMPTY");
                    }
                    if (message.equals("Void Filter failure check begins")) {
                        System.out.println("VOID_FILTER_PACKET FAILURE_CHECK_BEGIN");
                    } else if (message.equals("Void Filter failure check ends")) {
                        System.out.println("VOID_FILTER_PACKET FAILURE_CHECK_END");
                    } else if (message.startsWith("The Void Filter could not save")) {
                        System.out.println("VOID_FILTER_PACKET FAILURE");
                    } else if (message.startsWith("Repaired and activated the Void Filter")
                        || message.startsWith("Cleared the inactive Void Filter")
                        || message.startsWith("Added ") && message.endsWith("to the Void Filter.")
                        || message.startsWith("Returned ") && message.endsWith("to your inventory.")) {
                        System.out.println("VOID_FILTER_PACKET SUCCESS");
                    }
                }
                feedback.receive(packet);
                gestures.receive(session, packet);
                crafts.receive(session, packet);
                placement.receive(session, packet);
            }

            @Override
            public void disconnected(DisconnectedEvent event) {
                System.out.println(event.getReason());
                if (event.getCause() != null) event.getCause().printStackTrace();
                done.countDown();
            }
        });
        session.connect(true);
        System.exit(done.await(90, TimeUnit.SECONDS) ? 0 : 1);
    }

    private static final class FeedbackPackets {
        private boolean capturing;
        private boolean capturingPickup;

        void receive(Packet packet) {
            if (packet instanceof ClientboundSystemChatPacket chat) {
                String text = PlainTextComponentSerializer.plainText().serialize(chat.getContent());
                if (text.startsWith("Nexus pickup sound ")) {
                    String phase = text.substring("Nexus pickup sound ".length());
                    capturingPickup = !phase.equals("end");
                    System.out.println("NEXUS_PICKUP_SOUND " + phase);
                } else if (text.equals("Nexus feedback begins")) {
                    capturing = true;
                    System.out.println("P3_01 BEGIN");
                } else if (text.equals("Nexus feedback ends")) {
                    capturing = false;
                    System.out.println("P3_01 END");
                } else if (capturing) {
                    message(text, chat.isOverlay());
                }
            } else if (capturing && packet instanceof ClientboundSetActionBarTextPacket actionBar) {
                message(PlainTextComponentSerializer.plainText().serialize(actionBar.getText()), true);
            } else if ((capturing || capturingPickup) && packet instanceof ClientboundSoundPacket sound) {
                String key = sound.getSound().getName();
                if (!key.contains(":")) key = "minecraft:" + key;
                if (capturingPickup && key.equals("minecraft:entity.item.pickup")) {
                    System.out.println("NEXUS_PICKUP_SOUND " + sound.getCategory() + " " + sound.getVolume() + " " + sound.getPitch());
                }
                if (!capturing) return;
                if (sound.getCategory().name().equals("PLAYER") && (key.contains("soul_escape")
                    || key.contains("block.ender_chest") || key.contains("block.vault.insert_item") || key.contains("item.bundle"))) {
                    System.out.println("P3_01 PERSONAL " + key);
                }
                if (sound.getCategory().name().equals("BLOCK") && key.contains("block.ender_chest")) {
                    System.out.println("P3_01 WORLD " + key);
                }
            }
        }

        private void message(String text, boolean overlay) {
            if (text.equals("Deep within the Nexus, a trace of the End lingers.")) {
                System.out.println("P3_01 UNLOCK " + (overlay ? "ACTION_BAR" : "CHAT"));
            } else if (text.equals("Your inventory is full.")) {
                System.out.println("P3_01 FULL");
            } else if (text.contains("released 11 excess blocks")) {
                System.out.println("P3_01 CULL");
            }
        }
    }

    private static final class PlacementGestures {
        private int sequence;

        void receive(Session session, Packet packet) {
            if (!(packet instanceof ClientboundSystemChatPacket chat)) return;
            String text = PlainTextComponentSerializer.plainText().serialize(chat.getContent());
            if (!text.startsWith("Nexus placement probe ")) return;
            var parts = text.substring("Nexus placement probe ".length()).split(" ");
            if (parts[0].equals("place")) {
                var support = Vector3i.from(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
                session.send(new ServerboundUseItemOnPacket(support, Direction.UP, Hand.MAIN_HAND,
                    .5f, 1f, .5f, false, false, ++sequence));
            } else {
                PlayerAction action = parts[0].equals("drop-stack") ? PlayerAction.DROP_ITEM_STACK : PlayerAction.DROP_ITEM;
                session.send(new ServerboundPlayerActionPacket(action, Vector3i.ZERO, Direction.DOWN, ++sequence));
            }
        }
    }

    private static final class CraftGestures {
        private int container;
        private int state;

        void receive(Session session, Packet packet) {
            if (packet instanceof ClientboundOpenScreenPacket open) {
                container = open.getContainerId();
                state = 0;
            } else if (packet instanceof ClientboundContainerSetContentPacket content && content.getContainerId() == container) {
                state = content.getStateId();
            } else if (packet instanceof ClientboundContainerSetSlotPacket slot && slot.getContainerId() == container) {
                state = slot.getStateId();
            } else if (packet instanceof ClientboundSystemChatPacket chat) {
                String message = PlainTextComponentSerializer.plainText().serialize(chat.getContent());
                if (message.startsWith("Nexus craft probe ")) {
                    String[] parts = message.substring("Nexus craft probe ".length()).split(" ");
                    System.out.println("P1_14_BEGIN " + parts[0]);
                    click(session, parts[1]);
                } else if (message.startsWith("Nexus craft verified ")) {
                    System.out.println("P1_14_END " + message.substring("Nexus craft verified ".length()));
                } else if (message.equals("The Nexus widens; the Nexus remembers more.")) {
                    System.out.println("P1_14_SUCCESS");
                }
            }
        }

        private void click(Session session, String gesture) {
            ContainerActionType type;
            ContainerAction action;
            switch (gesture) {
                case "left" -> {
                    type = ContainerActionType.CLICK_ITEM;
                    action = ClickItemAction.LEFT_CLICK;
                }
                case "shift" -> {
                    type = ContainerActionType.SHIFT_CLICK_ITEM;
                    action = ShiftClickItemAction.LEFT_CLICK;
                }
                case "number" -> {
                    type = ContainerActionType.MOVE_TO_HOTBAR_SLOT;
                    action = MoveToHotbarAction.SLOT_9;
                }
                case "drop", "control-drop" -> {
                    type = ContainerActionType.DROP_ITEM;
                    action = gesture.equals("drop") ? DropItemAction.DROP_FROM_SELECTED : DropItemAction.DROP_SELECTED_STACK;
                }
                default -> throw new IllegalArgumentException(gesture);
            }
            System.out.println("Craft click container=" + container + " state=" + state + " " + type + " " + action);
            session.send(new ServerboundContainerClickPacket(container, state, 0, type, action, null, Map.of()));
        }
    }

    private static final class CreativeGestures {
        private ClientboundContainerSetContentPacket before;
        private boolean sent;
        private boolean gotCreativeCorrection;
        private boolean resynced;

        void receive(Session session, Packet packet) {
            if (packet instanceof ClientboundContainerSetContentPacket contents && contents.getContainerId() != 0) {
                if (!sent) {
                    before = contents;
                } else if (!resynced && gotCreativeCorrection && contents.getContainerId() == before.getContainerId()
                    && Objects.equals(before.getCarriedItem(), contents.getCarriedItem())
                    && Arrays.equals(before.getItems(), contents.getItems())) {
                    resynced = true;
                    System.out.println("NEXUS_CREATIVE_CLIENT_RESYNC_PASS");
                }
            } else if (sent && packet instanceof ClientboundContainerSetSlotPacket slot
                && slot.getContainerId() == 0 && slot.getSlot() == 38) {
                gotCreativeCorrection = true;
            } else if (!sent && packet instanceof ClientboundSystemChatPacket chat
                && PlainTextComponentSerializer.plainText().serialize(chat.getContent()).equals("Nexus creative gesture probe")) {
                if (before == null || before.getCarriedItem() == null || before.getItems()[0] == null) {
                    throw new IllegalStateException("The creative gesture probe did not receive its cursor and icon");
                }
                sent = true;
                var cursor = before.getCarriedItem();
                var carried = new HashedStack(cursor.getId(), cursor.getAmount(), Map.of(), Set.of());
                session.send(new ServerboundContainerClickPacket(before.getContainerId(), before.getStateId(), 0,
                    ContainerActionType.CREATIVE_GRAB_MAX_STACK, CreativeGrabAction.GRAB, carried, Map.of()));
                session.send(new ServerboundSetCreativeModeSlotPacket((short) 37, null));
                session.send(new ServerboundSetCreativeModeSlotPacket((short) 38, before.getItems()[0]));
            }
        }
    }
}

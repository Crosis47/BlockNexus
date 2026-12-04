package com.example.blocknexus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

final class NexusBannerRamblings {
    private static final List<String> RAMBLING_LINES = List.of(
        "\u00A78\u00A7oThe seventh margin hums, but only when ignored.",
        "\u00A78\u00A7oCount the dust between nodes; the Nexus already has.",
        "\u00A78\u00A7oGrass remembers being stone in the lower folds.",
        "\u00A78\u00A7oDo not read the sigil aloud unless the book blinks first.",
        "\u00A78\u00A7oThe left-hand node is lying again.",
        "\u00A78\u00A7oBlocks queue where the lantern-light bends.",
        "\u00A78\u00A7oThree knocks opens nothing; the fourth asks questions.",
        "\u00A78\u00A7oI mapped the Nexus once. It moved the stairs.",
        "\u00A78\u00A7oThe ink is dry, but the path is still wet.",
        "\u00A78\u00A7oIf the node smells of rain, do not trust the coal.",
        "\u00A78\u00A7oEvery banner in the margin is a warning in poor disguise.",
        "\u00A78\u00A7oThe Nexus eats certainty before it eats distance.",
        "\u00A78\u00A7oThere is a shelf in the Nexus that only appears to lost tools.",
        "\u00A78\u00A7oBin nine insists the sheep were here first.",
        "\u00A78\u00A7oDo not follow the neat handwriting. It belongs to the Nexus.",
        "\u00A78\u00A7oThe cover opens easier when the moon is facing away.",
        "\u00A78\u00A7oCoal, chalk, bone meal, silence. One of these is a key.",
        "\u00A78\u00A7oThe margins widen whenever no one is watching the spine.",
        "\u00A78\u00A7oA straight path through the Nexus is usually a trap.",
        "\u00A78\u00A7oThe Nexus files rain under stone and thunder under wool.",
        "\u00A78\u00A7oIf the ink curls upward, the nearest Block is listening.",
        "\u00A78\u00A7oA quiet shelf is never empty; it is only pretending.",
        "\u00A78\u00A7oPart of the Nexus's Block taxonomy grew out of Crosis47's field notes.",
        "\u00A78\u00A7oThe Nexus misplaces ladders whenever the node count reaches eleven.",
        "\u00A78\u00A7oThe sigils are nonsense until they are suddenly directions.",
        "\u00A78\u00A7oOne annotation dissolves into \u00A7kstatic\u00A7r\u00A78\u00A7o before the sentence finishes.",
        "\u00A78\u00A7oTwo Nexuses agree only when neither is open.",
        "\u00A78\u00A7oThe Archive is strongest where the handwriting frays.",
        "\u00A78\u00A7oShared sigils drift unless watched by three careful eyes.",
        "\u00A78\u00A7oSomeone crossed out the safe path. It was wise of them.",
        "\u00A78\u00A7oThe same Block answers faster when asked by different nodes.",
        "\u00A78\u00A7oDo not number the doors in the Nexus. They change out of spite.",
        "\u00A78\u00A7oI lent the Nexus a node once. It returned a staircase.",
        "\u00A78\u00A7oLinked margins whisper louder than solitary ones.",
        "\u00A78\u00A7oThe sigils align at dusk, or perhaps they only pretend to.",
        "\u00A78\u00A7oEvery shared ledger grows teeth in the deeper folds.",
        "\u00A78\u00A7oIf one node forgets, another remembers badly.",
        "\u00A78\u00A7oThe Nexus keeps copies of voices and misfiles most of them.",
        "\u00A78\u00A7oNever trust a clean diagram of a labyrinth.",
        "\u00A78\u00A7oThe banner marks the node, but the node marks you back.",
        "\u00A78\u00A7oSome ramblings are instructions once the Nexus is tired enough.",
        "\u00A78\u00A7oThe margin briefly reads \u00A7kNEXUS OPENS HERE\u00A7r\u00A78\u00A7o, then denies it.",
        "\u00A78\u00A7oA shared Block arrives sooner if both nodes disagree politely.",
        "\u00A78\u00A7oThe Archive hates symmetry and tolerates cooperation.",
        "\u00A78\u00A7oEvery extra witness changes the corridor by one impossible turn.",
        "\u00A78\u00A7oInk borrowed from another Nexus always comes back colder.",
        "\u00A78\u00A7oThe linked margins keep score in a language made of splinters.",
        "\u00A78\u00A7oA seal in the corner keeps spelling your name as \u00A7k::::\u00A7r\u00A78\u00A7o.",
        "\u00A78\u00A7oWhen two nodes point inward, the Nexus pretends not to notice.",
        "\u00A78\u00A7oSome of the Nexus's more stable sigils are quietly attributed to HappySpleen.",
        "\u00A78\u00A7oThe safest shared pathway is the one that looks mildly offended.",
        "\u00A78\u00A7oIf the banners match too well, the Blocks are already moving.",
        "\u00A78\u00A7oThe Archive remembers who arrived first and lies about it."
    );

    private NexusBannerRamblings() {
    }

    static List<String> randomLore() {
        List<String> pool = new ArrayList<>(RAMBLING_LINES);
        Collections.shuffle(pool);
        return new ArrayList<>(pool.subList(0, Math.min(1, pool.size())));
    }
}
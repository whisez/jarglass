package com.jarglass.engine;

import java.util.*;

/**
 * Well-known open-source libraries that clients and "fat" mod jars commonly bundle. When the user asks to skip
 * them, their classes are still given to the decompiler as context but no source is written for them.
 */
final class Libraries {
    private Libraries() {}

    /** package prefix -> display name */
    static final Map<String, String> KNOWN = new LinkedHashMap<>();

    static {
        String[][] l = {
                {"com/viaversion/", "ViaVersion"}, {"net/raphimc/", "ViaFabricPlus / ViaBedrock"}, {"net/lenni0451/", "Lenni0451 libs"},
                {"net/caffeinemc/", "Sodium / Lithium"}, {"me/jellysquid/", "Sodium (eski)"}, {"net/irisshaders/", "Iris"},
                {"net/coderbot/", "Iris (eski)"}, {"de/maxhenkel/", "Simple Voice Chat"}, {"me/shedaniel/", "Cloth Config"},
                {"dev/isxander/", "YACL"}, {"io/jsonwebtoken/", "JJWT"}, {"org/locationtech/", "JTS"},
                {"com/seedfinding/", "SeedFinding"}, {"org/cloudburstmc/", "Cloudburst"}, {"org/msgpack/", "MessagePack"},
                {"eu/pb4/", "Placeholder API"}, {"org/quiltmc/", "Quilt libs"}, {"com/terraformersmc/", "Mod Menu"},
                {"page/langeweile/", "Ok Zoomer"}, {"dev/babbaj/", "Baritone pathfinder"}, {"baritone/", "Baritone"},
                {"net/fabricmc/", "Fabric API / Loader"}, {"com/llamalad7/", "MixinExtras"}, {"org/spongepowered/", "Mixin"},
                {"kotlin/", "Kotlin"}, {"kotlinx/", "Kotlinx"}, {"org/jetbrains/annotations/", "JetBrains annotations"},
                {"com/google/", "Google (Guava/Gson)"}, {"org/apache/", "Apache Commons"}, {"it/unimi/", "fastutil"},
                {"io/netty/", "Netty"}, {"org/lwjgl/", "LWJGL"}, {"org/joml/", "JOML"}, {"com/github/benmanes/", "Caffeine"},
                {"org/w3c/", "W3C DOM"}, {"org/jcp/", "XML Security"}, {"me/flashyreese/", "Sodium Extra"},
                {"oshi/", "OSHI"}, {"org/slf4j/", "SLF4J"}, {"com/fasterxml/", "Jackson"}, {"okhttp3/", "OkHttp"},
                {"okio/", "Okio"}, {"org/yaml/", "SnakeYAML"}, {"org/json/", "org.json"}, {"com/electronwill/", "NightConfig"},
                {"dev/kastle/", "Kastle WebRTC"}, {"org/bouncycastle/", "BouncyCastle"}, {"club/minnced/", "Discord RPC"},
                {"com/jagrosh/", "Discord IPC"}, {"fun/crashsystem/", "jDRPC"}, {"org/objectweb/asm/", "ASM"},
                {"com/mojang/authlib/", "Authlib"}, {"com/mojang/brigadier/", "Brigadier"}, {"com/mojang/datafixers/", "DataFixerUpper"},
                {"com/mojang/serialization/", "Codec"}, {"com/mojang/logging/", "Mojang logging"}, {"io/github/ladysnake/", "Ladysnake libs"},
                {"squeek/", "AppleSkin"}, {"kroppeb/", "Stareval"}, {"org/anarres/", "JCPP"}, {"de/javagl/", "JglTF"},
                {"javax/", "javax"}, {"jakarta/", "Jakarta"}, {"org/intellij/", "IntelliJ annotations"},
        };
        for (String[] e : l) KNOWN.put(e[0], e[1]);
    }

    /**
     * Library prefixes to skip for this jar: every known prefix except those that contain the mod's own code
     * (its entrypoints / mixin packages), so decompiling e.g. Sodium itself never skips Sodium.
     */
    static Set<String> skippable(Collection<String> ownClassesOrPackages) {
        Set<String> out = new LinkedHashSet<>();
        outer:
        for (String p : KNOWN.keySet()) {
            for (String own : ownClassesOrPackages) if (own.startsWith(p)) continue outer;
            out.add(p);
        }
        return out;
    }

    static String match(String internalName, Set<String> prefixes) {
        for (String p : prefixes) if (internalName.startsWith(p)) return p;
        return null;
    }
}

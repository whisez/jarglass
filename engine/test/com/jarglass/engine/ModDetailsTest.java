package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Mod kartının gösterdiği bilgiler. */
class ModDetailsTest {
    @TempDir Path dir;

    @Test
    void fabric_dependenciesEntryPointsMixinsAndWidener() throws Exception {
        Map<String, byte[]> e = new TreeMap<>(Samples.compile(dir, "m", 17, Map.of(
                "org/spongepowered/asm/mixin/Mixin", "package org.spongepowered.asm.mixin; public @interface Mixin { Class<?>[] value() default {}; String[] targets() default {}; }",
                "m/Start", "package m; public class Start { public void onInitialize() {} }",
                "m/x/DogMixin", "package m.x; @org.spongepowered.asm.mixin.Mixin(m.Start.class) public class DogMixin {}")));
        e.remove("org/spongepowered/asm/mixin/Mixin.class");
        e.put("fabric.mod.json", Samples.text("{\"id\":\"m\",\"entrypoints\":{\"main\":[\"m.Start\"]},\"mixins\":[\"m.mixins.json\"],\"accessWidener\":\"m.accesswidener\",\"depends\":{\"fabricloader\":\">=0.15\"}}"));
        e.put("m.mixins.json", Samples.text("{\"package\":\"m.x\",\"mixins\":[\"DogMixin\"]}"));
        e.put("m.accesswidener", Samples.text("accessWidener\tv2\tnamed\n# x\naccessible\tclass\tm/Start\n"));
        Path jar = Samples.jar(dir.resolve("m.jar"), e);
        Path out = Samples.run(Samples.config(dir, jar));
        String json = Out.GSON.toJson(OutputIndex.modInfo(out));
        for (String s : List.of("fabricloader", "m.Start", "m.x.DogMixin", "src/main/java/m/x/DogMixin.java", "m.accesswidener")) assertTrue(json.contains(s), s + " yok: " + json);
        assertEquals(1, ModDetails.widener("accessWidener\tv2\tnamed\n# x\naccessible\tclass\tm/Start\n").size());
        assertEquals(1, ModDetails.transformer("# x\npublic net.minecraft.X f_1_ # y\n").size());
    }
}

package com.jarglass.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for {@link Hygiene#fixPackageInfo}: a real bug found and fixed in this project.
 * Every decompiler (Vineflower, CFR, Procyon, JD-Core) emits a {@code package-info.class} as a literal
 * {@code interface package-info { }} — illegal Java (a hyphen is not a legal identifier character) — with
 * its annotation attached to the bogus type instead of the package statement. This must be rewritten into
 * the only form that is actually valid Java.
 */
class HygieneTest {

    @Test
    void packageInfoWithAnnotation_isRewrittenToValidJava() {
        String broken = """
                package com.google.gson;

                import com.google.errorprone.annotations.CheckReturnValue;

                @CheckReturnValue
                interface package-info {
                }
                """;
        String fixed = Hygiene.fixPackageInfo(broken);
        assertFalse(fixed.contains("package-info"), "the illegal synthetic type must be gone entirely");
        assertFalse(fixed.contains("interface"), "no type declaration should remain in a package-info file");
        // the annotation belongs *before* the package statement — the only place the JLS allows it there
        int annoIdx = fixed.indexOf("@CheckReturnValue");
        int pkgIdx = fixed.indexOf("package com.google.gson;");
        assertTrue(annoIdx >= 0 && pkgIdx >= 0 && annoIdx < pkgIdx,
                "the annotation must be moved to right before the package declaration");
    }

    @Test
    void packageInfoWithoutAnnotation_isJustStrippedOfTheBogusType() {
        String broken = """
                package com.example;

                interface package-info {
                }
                """;
        String fixed = Hygiene.fixPackageInfo(broken);
        assertFalse(fixed.contains("package-info"));
        assertTrue(fixed.contains("package com.example;"));
    }

    @Test
    void ordinarySource_isLeftCompletelyUnchanged() {
        String ordinary = """
                package com.example;

                public class Foo {
                    void bar() {}
                }
                """;
        assertEquals(ordinary, Hygiene.fixPackageInfo(ordinary), "a file that isn't package-info must never be touched");
    }
}

package com.jarglass.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for {@link MethodSplicer}. Every test asserts that recovery picked the CORRECT
 * donor implementation for the CORRECT method (by owner + name + parameters) — never merely that
 * {@code splice()} returned some non-null text, which would prove nothing.
 */
class MethodSplicerTest {

    private static final String FAIL_COMMENT = "        // " + MethodSplicer.VF_FAIL + "\n";

    // ------------------------------------------------------------------ method identity

    @Test
    void overloadedMethods_onlyTheFailedOverloadIsReplaced() {
        String base = """
                package p;
                public class Foo {
                    public int foo(int x) {
                %s                    }
                    public int foo(String x) {
                        return 2;
                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    public int foo(int x) {
                        return 111;
                    }
                    public int foo(String x) {
                        return 222;
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertEquals(1, r.replaced, "exactly one overload should have been repaired");
        assertTrue(r.text.contains("return 111;"), "foo(int) must be replaced with the donor's foo(int) body");
        assertFalse(r.text.contains("return 222;"), "foo(String) was never failing — its donor body must NOT be pulled in");
        assertTrue(r.text.contains("return 2;"), "the original, already-working foo(String) body must be left untouched");
        assertEquals(0, r.remainingFailures);
    }

    @Test
    void sameMethodNameInDifferentClasses_matchedByOwnerNotJustName() {
        String base = """
                package p;
                public class Foo {
                    public static class A {
                        public int bar() {
                %s                        }
                    }
                    public static class B {
                        public int bar() {
                            return 9;
                        }
                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    public static class A {
                        public int bar() {
                            return 101;
                        }
                    }
                    public static class B {
                        public int bar() {
                            return 999;
                        }
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertEquals(1, r.replaced);
        assertTrue(r.text.contains("return 101;"), "A.bar() must be repaired from A's donor, not B's");
        assertFalse(r.text.contains("return 999;"), "B.bar() was already fine; A's repair must not leak B's body in");
    }

    @Test
    void constructorIsReplacedLikeAnyOtherMethod() {
        String base = """
                package p;
                public class Foo {
                    public Foo(int x) {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    public Foo(int x) {
                        this.field = x * 2;
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertEquals(1, r.replaced);
        assertTrue(r.text.contains("this.field = x * 2;"));
    }

    @Test
    void staticInitializerIsReplaced() {
        String base = """
                package p;
                public class Foo {
                    static int VALUE;
                    static {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    static int VALUE;
                    static {
                        VALUE = 42;
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertEquals(1, r.replaced, "the static initialiser (<clinit>) must be recognised as a repairable unit");
        assertTrue(r.text.contains("VALUE = 42;"));
    }

    // ------------------------------------------------------------------ donor rejection

    @Test
    void donorMethodThatIsItselfFailing_isNeverUsed() {
        String base = """
                package p;
                public class Foo {
                    public int foo() {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donorAlsoFailed = """
                package p;
                public class Foo {
                    public int foo() {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        MethodSplicer.Result r = MethodSplicer.splice(base, donorAlsoFailed, "test");
        assertEquals(0, r.replaced, "a donor that failed just as hard must never be swapped in");
        assertEquals(1, r.remainingFailures);
    }

    @Test
    void methodMissingFromDonor_isLeftUntouched() {
        String base = """
                package p;
                public class Foo {
                    public int foo() {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donorWithoutFoo = """
                package p;
                public class Foo {
                    public int somethingElse() {
                        return 1;
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donorWithoutFoo, "test");
        assertEquals(0, r.replaced);
        assertEquals(1, r.remainingFailures);
        assertTrue(r.text.contains(MethodSplicer.VF_FAIL), "base is unchanged when the donor has no matching method");
    }

    @Test
    void noDonorAtAll_leavesTextUnchanged() {
        String base = """
                package p;
                public class Foo {
                    public int foo() {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        MethodSplicer.Result r = MethodSplicer.splice(base, null, "test");
        assertEquals(base, r.text);
        assertEquals(0, r.replaced);
    }

    // ------------------------------------------------------------------ the "<unrepresentable>" regression
    // (a real bug found and fixed in this project: Vineflower's placeholder for a synthetic parameter type
    // it couldn't reconstruct never reached a donor-repair attempt at all — see git history)

    @Test
    void unrepresentableParameterType_recoveredThroughArityFallback() {
        String base = """
                package p;
                public class Foo {
                    static class Inner {
                        Inner(<unrepresentable> x1) {
                            this();
                        }
                    }
                }
                """;
        String donor = """
                package p;
                public class Foo {
                    static class Inner {
                        Inner(Foo x1) {
                            this.outer = x1;
                        }
                    }
                }
                """;
        assertTrue(MethodSplicer.hardFailed(base), "an <unrepresentable> declaration must be treated as a hard failure");
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertEquals(1, r.replaced, "the arity-fallback match (same owner + name + param count) must kick in");
        assertTrue(r.text.contains("this.outer = x1;"));
        assertFalse(r.text.contains("<unrepresentable>"), "the invalid placeholder type must be gone from the final text");
    }

    // ------------------------------------------------------------------ preserved structure

    @Test
    void baseAnnotationIsKeptAndNotDuplicatedFromDonor() {
        String base = """
                package p;
                public class Foo {
                    @Override
                    public String toString() {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    public String toString() {
                        return "donor";
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertEquals(1, r.replaced);
        long overrideCount = r.text.lines().filter(l -> l.trim().equals("@Override")).count();
        assertEquals(1, overrideCount, "the base's own @Override must survive, and not be duplicated");
        assertTrue(r.text.contains("return \"donor\";"));
    }

    @Test
    void conflictingImport_isFullyQualifiedRatherThanLeftAmbiguous() {
        String base = """
                package p;
                import com.herpackage.Util;
                public class Foo {
                    public int foo() {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                import com.otherpackage.Util;
                public class Foo {
                    public int foo() {
                        return Util.compute();
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertEquals(1, r.replaced);
        assertTrue(r.text.contains("com.otherpackage.Util.compute()"),
                "the donor's Util (a different class than the base's own Util import) must be fully qualified, never left as a bare, now-ambiguous \"Util\"");
    }

    // ------------------------------------------------------------------ lexer correctness (not fooled by text)

    @Test
    void methodLikeTextInsideStringLiteral_isNotParsedAsAMethod() {
        String src = """
                package p;
                public class Foo {
                    String s = "public void fake(int x) {";
                    public int real() {
                        return 1;
                    }
                }
                """;
        var methods = MethodSplicer.methods(java.util.Arrays.asList(src.split("\n", -1)));
        assertEquals(1, methods.size(), "only the real method must be found; the string literal must not fool the lexer");
    }

    @Test
    void methodLikeTextInsideComment_isNotParsedAsAMethod() {
        String src = """
                package p;
                public class Foo {
                    // public void fake(int x) {
                    /* public void alsoFake(int x) { */
                    public int real() {
                        return 1;
                    }
                }
                """;
        var methods = MethodSplicer.methods(java.util.Arrays.asList(src.split("\n", -1)));
        assertEquals(1, methods.size(), "line and block comments that merely look like a method header must be ignored");
    }

    @Test
    void methodDeclarationWrappedAcrossMultipleLines_isAKnownLimitation() {
        // Documents current behaviour rather than asserting something untrue: this parser is explicitly a
        // one-line-per-declaration lexer (see the class Javadoc) because that always matches Vineflower/CFR
        // output in practice. A hand-wrapped declaration — never produced by either decompiler — is not
        // recognised as a method at all. That is a real, stated limitation, not a silent bug.
        String src = """
                package p;
                public class Foo {
                    public int real(
                        int x) {
                        return 1;
                    }
                }
                """;
        var methods = MethodSplicer.methods(java.util.Arrays.asList(src.split("\n", -1)));
        assertEquals(0, methods.size(), "a declaration split across lines is not recognised — known limitation, see comment above");
    }

    @Test
    void genericMethodSignature_isRecognisedAndParamCounted() {
        String src = """
                package p;
                public class Foo {
                    public <T extends Comparable<T>> T identity(T x) {
                        return x;
                    }
                }
                """;
        var methods = MethodSplicer.methods(java.util.Arrays.asList(src.split("\n", -1)));
        assertEquals(1, methods.size(), "a generic method declaration must still be recognised");
        assertEquals(1, methods.get(0).paramCount);
    }
}

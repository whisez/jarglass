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
    void fallbackLexer_doesNotRecogniseWrappedDeclarations() {
        // The line-based lexer is only the FALLBACK now (for text that isn't parseable Java). It assumes one
        // declaration per line, as Vineflower/CFR emit. This pins that the fallback alone still can't see a
        // wrapped declaration — the AST path (tested below) is what handles it.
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
        assertEquals(0, methods.size(), "the fallback lexer does not recognise a wrapped declaration");
    }

    // ------------------------------------------------------------------ AST path (primary)

    @Test
    void wrappedMultiLineDeclaration_isRecoveredThroughTheAstPath() {
        String base = """
                package p;
                public class Foo {
                    public java.util.Map<String, java.util.List<Integer>> build(
                            String key,
                            int... values) {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    public java.util.Map<String, java.util.List<Integer>> build(String key, int... values) {
                        return java.util.Map.of(key, java.util.List.of(values.length));
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertTrue(r.usedAst, "both sides are valid Java, so the AST path must be the one used");
        assertEquals(1, r.replaced, "a declaration wrapped over three lines must still be matched and repaired");
        assertTrue(r.text.contains("java.util.Map.of(key, java.util.List.of(values.length))"));
        assertEquals(0, r.remainingFailures);
        assertNotNull(AstMethodSplicer.parse(r.text), "the repaired file must still be valid Java");
    }

    @Test
    void astPath_qualifiesRealReferencesButNeverTouchesStringLiterals() {
        // The old text-based qualify() would also rewrite "Util" inside a string literal — the AST path edits only
        // real type / scope references.
        String base = """
                package p;
                import com.herpackage.Util;
                public class Foo {
                    public String foo() {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                import com.otherpackage.Util;
                public class Foo {
                    public String foo() {
                        // calls Util below
                        return "use Util here: " + Util.compute();
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertTrue(r.usedAst);
        assertEquals(1, r.replaced);
        assertTrue(r.text.contains("com.otherpackage.Util.compute()"), "the real scope reference must be qualified");
        assertTrue(r.text.contains("\"use Util here: \""), "the string literal must be left exactly as it was");
        assertTrue(r.text.contains("// calls Util below"), "a comment mentioning the name must be left exactly as it was");
    }

    @Test
    void textFallbackPath_stillCorruptsStringLiterals_whichIsWhyItIsOnlyAFallback() {
        // Evidence, not aspiration: the same input through the old regex-based path rewrites the word inside the
        // string literal. That defect is the reason the AST path is primary; the lexer only runs for donor text
        // that isn't Java at all (where an AST simply cannot be built).
        String base = """
                package p;
                import com.herpackage.Util;
                public class Foo {
                    public String foo() {
                %s                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                import com.otherpackage.Util;
                public class Foo {
                    public String foo() {
                        return "use Util here: " + Util.compute();
                    }
                }
                """;
        MethodSplicer.Result text = MethodSplicer.spliceText(base, donor, "test");
        assertTrue(text.text.contains("\"use com.otherpackage.Util here: \""),
                "documents the old path's defect: it qualifies inside string literals");
        MethodSplicer.Result ast = MethodSplicer.splice(base, donor, "test");
        assertTrue(ast.text.contains("\"use Util here: \""), "the primary (AST) path does not");
    }

    @Test
    void astPath_leavesEverythingOutsideTheRepairedMethodByteForByteIdentical() {
        String untouched = """
                    public int   weird ( int a ,int b )   {   return a+b ;   }   // odd spacing kept
                """;
        String base = """
                package p;
                public class Foo {
                %s    public int foo() {
                %s    }
                }
                """.formatted(untouched, FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    public int weird(int a, int b) { return 0; }
                    public int foo() {
                        return 7;
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertTrue(r.usedAst);
        assertEquals(1, r.replaced);
        assertTrue(r.text.contains(untouched.stripTrailing()), "a member that wasn't failing must keep its exact original text");
        assertTrue(r.text.contains("return 7;"));
    }

    @Test
    void unparseableDonor_fallsBackToTheLexerPath() {
        // Procyon's unstructured fallback ("goto") is not Java — a real parser must reject it, and recovery must
        // then go through the line-based lexer rather than give up.
        String base = """
                package p;
                public class Foo {
                    public int foo() {
                %s    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    public int bar() {
                        goto lbl;
                    }
                    public int foo() {
                        return 5;
                    }
                }
                """;
        assertNull(AstMethodSplicer.parse(donor), "precondition: this donor is not parseable Java");
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertFalse(r.usedAst, "the AST path cannot apply here; the lexer fallback must have been used");
        assertEquals(1, r.replaced, "the fallback must still recover foo() from the otherwise-unparseable donor");
        assertTrue(r.text.contains("return 5;"));
    }

    @Test
    void astPath_ignoresMethodsOfAnonymousAndLocalClasses() {
        // Only members of named (top-level / member) types are matched: an anonymous class's run() inside foo()
        // must never be mistaken for, or swapped with, a top-level method of the same name.
        String base = """
                package p;
                public class Foo {
                    public Runnable foo() {
                %s                    }
                    public void run() {
                        System.out.println("outer run");
                    }
                }
                """.formatted(FAIL_COMMENT);
        String donor = """
                package p;
                public class Foo {
                    public Runnable foo() {
                        return new Runnable() {
                            public void run() {
                                System.out.println("anon run");
                            }
                        };
                    }
                    public void run() {
                        System.out.println("donor outer run");
                    }
                }
                """;
        MethodSplicer.Result r = MethodSplicer.splice(base, donor, "test");
        assertTrue(r.usedAst);
        assertEquals(1, r.replaced, "only foo() was failing");
        assertTrue(r.text.contains("anon run"), "foo() must be replaced with the donor's whole foo() body, anonymous class included");
        assertTrue(r.text.contains("\"outer run\""), "the base's own, working outer run() must be untouched");
        assertFalse(r.text.contains("donor outer run"), "the donor's outer run() must not have been pulled in");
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

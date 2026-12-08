package com.jarglass.engine;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression/behaviour tests for {@link Emulator}, the sandboxed bytecode interpreter used to run
 * decryptor code without ever loading or executing the jar's real classes.
 * <ul>
 *   <li>a real bug found and fixed in this project: {@code INSTANCEOF} on an emulated object must walk the
 *       in-jar class hierarchy correctly (direct interfaces, not just the superclass chain) rather than
 *       silently guessing — this pins both a true and a false result;</li>
 *   <li>the emulator's step budget must actually stop a runaway/infinite loop instead of hanging.</li>
 * </ul>
 * Classes are built directly as ASM tree {@link ClassNode}s (never written to real bytecode and never
 * loaded by a real classloader): {@link Emulator} only ever consumes {@code ClassNode}s.
 */
class EmulatorTest {

    private static MethodNode method(int access, String name, String desc, AbstractInsnNode... insns) {
        MethodNode m = new MethodNode(Opcodes.ASM9, access, name, desc, null, null);
        for (AbstractInsnNode in : insns) m.instructions.add(in);
        m.maxStack = 8;
        m.maxLocals = 8;
        return m;
    }

    private static ClassNode clazz(String name, String... interfaces) {
        ClassNode cn = new ClassNode();
        cn.version = Opcodes.V17;
        cn.access = Opcodes.ACC_PUBLIC;
        cn.name = name;
        cn.superName = null; // deliberately not java/lang/Object: these objects are never really loaded/run by a JVM
        for (String i : interfaces) cn.interfaces.add(i);
        return cn;
    }

    /** {@code class Dog implements Animal { Dog() {} }} (as a bare ClassNode: "Animal" need not exist as a class). */
    private static Map<String, ClassNode> buildAnimalHierarchy() {
        ClassNode dog = clazz("p/Dog", "p/Animal");
        dog.methods.add(method(Opcodes.ACC_PUBLIC, "<init>", "()V", new InsnNode(Opcodes.RETURN)));

        ClassNode cat = clazz("p/Cat");
        cat.methods.add(method(Opcodes.ACC_PUBLIC, "<init>", "()V", new InsnNode(Opcodes.RETURN)));

        ClassNode holder = clazz("p/Holder");
        holder.methods.add(method(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "check", "(Ljava/lang/Object;)Z",
                new VarInsnNode(Opcodes.ALOAD, 0),
                new TypeInsnNode(Opcodes.INSTANCEOF, "p/Animal"),
                new InsnNode(Opcodes.IRETURN)));

        Map<String, ClassNode> classes = new HashMap<>();
        classes.put("p/Dog", dog);
        classes.put("p/Cat", cat);
        classes.put("p/Holder", holder);
        return classes;
    }

    @Test
    void instanceOf_onEmulatedObjectImplementingTheInterface_isTrue() {
        Map<String, ClassNode> classes = buildAnimalHierarchy();
        Emulator emu = new Emulator(classes);
        Object dog = emu.callConstructor("p/Dog", "()V", new Object[0], null);
        Object result = emu.call("p/Holder", "check", "(Ljava/lang/Object;)Z", new Object[]{dog}, null);
        assertEquals(1, result, "a Dog implementing Animal must test true for instanceof Animal");
    }

    @Test
    void instanceOf_onEmulatedObjectNotImplementingTheInterface_isFalse() {
        Map<String, ClassNode> classes = buildAnimalHierarchy();
        Emulator emu = new Emulator(classes);
        Object cat = emu.callConstructor("p/Cat", "()V", new Object[0], null);
        Object result = emu.call("p/Holder", "check", "(Ljava/lang/Object;)Z", new Object[]{cat}, null);
        assertEquals(0, result, "a Cat NOT implementing Animal must test false for instanceof Animal, never true");
    }

    // ------------------------------------------------------------------ step budget / infinite loop guard

    @Test
    void runawayInfiniteLoop_isStoppedByTheStepBudget_ratherThanHanging() {
        ClassNode loop = clazz("p/Loop");
        LabelNode start = new LabelNode();
        MethodNode m = new MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "spin", "()V", null, null);
        m.instructions.add(start);
        m.instructions.add(new JumpInsnNode(Opcodes.GOTO, start)); // while (true) {}
        m.maxStack = 4;
        m.maxLocals = 4;
        loop.methods.add(m);

        Map<String, ClassNode> classes = new HashMap<>();
        classes.put("p/Loop", loop);
        Emulator emu = new Emulator(classes);

        assertThrows(Emulator.Fail.class, () -> emu.call("p/Loop", "spin", "()V", new Object[0], null),
                "an infinite loop must be aborted by the instruction budget, not left to hang forever");
    }
}

package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import org.springframework.asm.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;

import static org.springframework.asm.Opcodes.*;

/** Читает тела по фактически разрешённому дескриптору. Зависимости не загружаются в JVM. */
public final class BytecodeContracts {
    public static final DataKey<BytecodeContracts> KEY = new DataKey<>() {};
    private final List<Path> jars;
    private final Map<MethodCallExpr,List<Instruction>> sites = new IdentityHashMap<>();
    private final Map<String, Map<String, List<Instruction>>> classes = new ConcurrentHashMap<>();

    public BytecodeContracts(List<Path> jars) { this.jars = List.copyOf(jars); }

    private record Instruction(int opcode, int operand) {}
    private record Item(FlowValue value, SmtFormula.Term term) {}

    private Optional<Path> locate(String classFile) {
        for (Path jar : jars) {
            try (var file = new JarFile(jar.toFile(), false)) {
                if (file.getJarEntry(classFile) != null) return Optional.of(jar);
            } catch (IOException ignored) { }
        }
        return Optional.empty();
    }

    private Map<String, List<Instruction>> parse(String classFile) {
        var path = locate(classFile);
        if (path.isEmpty()) return Map.of();
        try (var jar = new JarFile(path.get().toFile(), false)) {
            var entry = jar.getJarEntry(classFile);
            if (jar.isMultiRelease() || entry == null || entry.getSize() < 0 || entry.getSize() > 2_000_000) return Map.of();
            var reader = new ClassReader(jar.getInputStream(entry));
            Map<String, List<Instruction>> result = new HashMap<>();
            reader.accept(new ClassVisitor(ASM9) {
                @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                           String signature, String[] exceptions) {
                    if ((access & (ACC_ABSTRACT | ACC_NATIVE | ACC_BRIDGE | ACC_SYNTHETIC)) != 0
                            || ((access & (ACC_STATIC | ACC_FINAL | ACC_PRIVATE)) == 0 && (reader.getAccess() & ACC_FINAL) == 0))
                        return null;
                    Type[] parameters = Type.getArgumentTypes(descriptor);
                    for (var p : parameters) if (p.getSize() != 1) return null;
                    return new Code(result, name + descriptor, (access & ACC_STATIC) != 0 ? 0 : 1);
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return Map.copyOf(result);
        } catch (RuntimeException | IOException ignored) { return Map.of(); }
    }

    private static final class Code extends MethodVisitor {
        private final Map<String, List<Instruction>> output;
        private final String key;
        private final int offset;
        private final List<Instruction> instructions = new ArrayList<>();
        private boolean valid = true;

        Code(Map<String, List<Instruction>> output, String key, int offset) {
            super(ASM9);
            this.output = output;
            this.key = key;
            this.offset = offset;
        }
        private void emit(int op, int operand) {
            if (instructions.size() >= 24) valid = false;
            if (valid) instructions.add(new Instruction(op, operand));
        }
        @Override public void visitVarInsn(int op, int slot) {
            if ((op == ILOAD || op == ALOAD) && slot >= offset) emit(op, slot - offset);
            else valid = false;
        }
        @Override public void visitInsn(int op) {
            if (op >= ICONST_M1 && op <= ICONST_5) emit(BIPUSH, op - ICONST_0);
            else if (op == IADD || op == ISUB || op == IMUL || op == ACONST_NULL || op == IRETURN || op == ARETURN)
                emit(op, 0);
            else valid = false;
        }
        @Override public void visitIntInsn(int op, int value) {
            if (op == BIPUSH || op == SIPUSH) emit(BIPUSH, value);
            else valid = false;
        }
        @Override public void visitLdcInsn(Object value) {
            if (value instanceof Integer n) emit(BIPUSH, n);
            else valid = false;
        }
        @Override public void visitJumpInsn(int op, Label target) { valid = false; }
        @Override public void visitTypeInsn(int op, String type) { valid = false; }
        @Override public void visitFieldInsn(int op, String owner, String name, String desc) { valid = false; }
        @Override public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) { valid = false; }
        @Override public void visitInvokeDynamicInsn(String n, String d, Handle h, Object... args) { valid = false; }
        @Override public void visitIincInsn(int index, int increment) { valid = false; }
        @Override public void visitMultiANewArrayInsn(String descriptor, int dimensions) { valid = false; }
        @Override public void visitTableSwitchInsn(int min, int max, Label def, Label... labels) { valid = false; }
        @Override public void visitLookupSwitchInsn(Label def, int[] keys, Label[] labels) { valid = false; }
        @Override public void visitTryCatchBlock(Label start, Label end, Label handler, String type) { valid = false; }
        @Override public void visitEnd() {
            if (valid && !instructions.isEmpty()) output.put(key, List.copyOf(instructions));
        }
    }

    private List<Instruction> resolve(MethodCallExpr call) {
        try {
            if (!(call.resolve() instanceof JavassistMethodDeclaration target)
                    || target.getNumberOfParams()!=call.getArguments().size()) return List.of();
            String file = target.declaringType().getQualifiedName().replace('.', '/') + ".class";
            return classes.computeIfAbsent(file, this::parse).getOrDefault(target.getName()+target.toDescriptor(),List.of());
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    FlowValue evaluate(MethodCallExpr call, List<FlowValue> args, SmtFormula formulas, Map<String, String> types) {
        try {
            List<Instruction> code;
            synchronized (sites) {
                code = sites.computeIfAbsent(call, this::resolve);
            }
            if (code.isEmpty()) return null;
            var stack = new ArrayDeque<Item>();
            for (Instruction insn : code) {
                int n = insn.operand;
                switch (insn.opcode) {
                    case ILOAD, ALOAD -> {
                        if (n >= args.size()) return null;
                        stack.push(new Item(args.get(n), formulas.read(call.getArgument(n), types)));
                    }
                    case BIPUSH -> stack.push(new Item(FlowValue.number(n,n), new SmtFormula.Literal(n, false)));
                    case ACONST_NULL -> stack.push(new Item(FlowValue.nullValue("метод из JAR возвращает null", call), null));
                    case IADD, ISUB, IMUL -> {
                        Item b = stack.pop(), a = stack.pop();
                        if (!a.value.numeric() || !b.value.numeric()) return null;
                        Operator op = insn.opcode == IADD ? Operator.PLUS : insn.opcode == ISUB ? Operator.MINUS : Operator.MULTIPLY;
                        stack.push(new Item(FlowValue.number(a.value.range().arithmetic(op, b.value.range())),
                                a.term == null || b.term == null ? null : new SmtFormula.Operation(a.term, op, b.term)));
                    }
                    case IRETURN, ARETURN -> {
                        if (stack.size() != 1 || insn != code.getLast()) return null;
                        Item result = stack.pop();
                        if (result.term != null && insn.opcode == IRETURN && call.getArguments().stream()
                                .allMatch(a -> a.isNameExpr() || a.isLiteralExpr())) formulas.known.put(call, result.term);
                        return result.value;
                    }
                    default -> { return null; }
                }
            }
        } catch (RuntimeException ignored) {
            // Отсутствие типа, повреждённый код или неоднозначный вызов не дают контракта.
        }
        return null;
    }
}

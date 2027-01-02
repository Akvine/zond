package ru.akvine.zond.rules.flow;

import static org.springframework.asm.Opcodes.*;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.symbolsolver.javassistmodel.JavassistMethodDeclaration;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.asm.*;
import ru.akvine.zond.loaders.ClassFiles;
import ru.akvine.zond.loaders.LibraryApi;
import ru.akvine.zond.loaders.ParserSession;
import ru.akvine.zond.rules.support.Types;

/** Читает тела по фактически разрешённому дескриптору. Зависимости не загружаются в JVM. */
public final class BytecodeContracts {
    public static final DataKey<BytecodeContracts> KEY = new DataKey<>() {};
    private final Function<String, Optional<Path>> libraryForClass;
    private final LibraryApi api;
    private final ClassFiles.Pool archives = ParserSession.archives();
    private final Map<MethodCallExpr, List<Instruction>> sites = new IdentityHashMap<>();
    private final Map<String, Map<String, List<Instruction>>> classes = new ConcurrentHashMap<>();
    private final Map<PackageInfo, Boolean> packages = new ConcurrentHashMap<>();
    private final Set<String> requiredColumnGetters = ConcurrentHashMap.newKeySet();
    private final Set<String> requiredAttributes = ConcurrentHashMap.newKeySet();
    private final Set<String> checkedEquals = ConcurrentHashMap.newKeySet();
    private final Map<String, Annotations> annotations = new ConcurrentHashMap<>();
    private final Map<MethodCallExpr, Annotations> resolved = new IdentityHashMap<>();

    public record PackageInfo(Path jar, String name) {}

    public enum Read {
        NONE,
        FIELD,
        ABSTRACT_GETTER
    }

    public record Annotations(boolean nullable, boolean required, Set<Integer> nonNull, Read read,
                              boolean deprecated, boolean pure, Set<Integer> checked) {
        public static final Annotations EMPTY = new Annotations(false, false, Set.of(), Read.NONE, false, false);

        public Annotations(boolean nullable, boolean required, Set<Integer> nonNull, Read read,
                           boolean deprecated, boolean pure) {
            this(nullable, required, nonNull, read, deprecated, pure, Set.of());
        }
    }

    public static final class Metadata extends MethodVisitor {
        private final LibraryNullness nullness;
        private final boolean generic;
        private final Map<String, Annotations> destination;
        private final String key;
        private final boolean abstractGetter;
        private boolean deprecated;

        public Metadata(MethodVisitor body, String key, Map<String, Annotations> destination, boolean abstractGetter,
                        LibraryNullness nullness, boolean generic) {
            super(ASM9, body);
            this.key = key;
            this.destination = destination;
            this.abstractGetter = abstractGetter;
            this.nullness = nullness;
            this.generic = generic;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
            if ("Ljava/lang/Deprecated;".equals(desc)) {
                deprecated = true;
            }
            return nullness.annotation(desc, -1);
        }

        @Override
        public AnnotationVisitor visitParameterAnnotation(int param, String desc, boolean visible) {
            return nullness.annotation(desc, param);
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int ref, TypePath path, String desc, boolean visible) {
            if (path != null && path.getLength() != 0) {
                return null;
            }
            TypeReference type = new TypeReference(ref);
            return switch (type.getSort()) {
                case TypeReference.METHOD_RETURN -> nullness.annotation(desc, -1);
                case TypeReference.METHOD_FORMAL_PARAMETER -> nullness.annotation(desc, type.getFormalParameterIndex());
                default -> null;
            };
        }

        @Override
        public void visitEnd() {
            super.visitEnd();
            boolean nullable = nullness.nullable();
            boolean required = nullness.resultRequired(generic);
            Set<Integer> nonNull = nullness.parameters(generic);
            if (deprecated || nullable || required || !nonNull.isEmpty() || !nullness.checked().isEmpty()) {
                destination.put(
                        key,
                        new Annotations(
                                nullable,
                                required,
                                nonNull,
                                mv instanceof Code code && code.readsField()
                                        ? Read.FIELD
                                        : abstractGetter ? Read.ABSTRACT_GETTER : Read.NONE,
                                deprecated, nullness.pure(), nullness.checked()));
            }
        }
    }

    public Annotations annotations(MethodCallExpr call) {
        synchronized (sites) {
            sites.computeIfAbsent(call, this::resolve);
            return resolved.getOrDefault(call, Annotations.EMPTY);
        }
    }

    public BytecodeContracts(List<Path> jars) {
        List<Path> classpath = List.copyOf(jars);
        this.libraryForClass = name -> locate(classpath, name.replace('.', '/') + ".class");
        this.api = new LibraryApi(libraryForClass, archives);
    }

    public BytecodeContracts(Function<String, Optional<Path>> libraryForClass) {
        this.libraryForClass = libraryForClass;
        this.api = new LibraryApi(libraryForClass, archives);
    }

    public LibraryApi api() {
        return api;
    }

    public Optional<String> version(MethodCallExpr call) {
        try {
            synchronized (Types.class) {
                if (Types.bytecodeMethod(call).orElse(null) instanceof JavassistMethodDeclaration method) {
                    return api.version(method.declaringType().getQualifiedName());
                }
            }
        } catch (RuntimeException | StackOverflowError unavailable) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    public record DeclaredReturn(String type, boolean exactLibrary) {
    }

    /** Дескриптор доступен даже при отсутствии JAR с возвращаемым классом. Для обобщений он даёт только стирание. */
    public static Optional<DeclaredReturn> declaredReturn(MethodCallExpr call) {
        try {
            String owner;
            String descriptor;
            synchronized (Types.class) {
                if (!(Types.bytecodeMethod(call).orElse(null) instanceof JavassistMethodDeclaration method)
                        || method.getNumberOfParams() != call.getArguments().size()) {
                    return Optional.empty();
                }
                owner = method.declaringType().getQualifiedName();
                descriptor = method.toDescriptor();
            }
            Type result = Type.getReturnType(descriptor);
            if (result.getSort() != Type.OBJECT) {
                return Optional.empty();
            }
            boolean exact = call.findCompilationUnit().flatMap(unit -> unit.findData(KEY))
                    .flatMap(contracts -> contracts.libraryForClass.apply(owner)).isPresent();
            return Optional.of(new DeclaredReturn(result.getClassName(), exact));
        } catch (RuntimeException | StackOverflowError unavailable) {
            return Optional.empty();
        }
    }

    /** Только чтение обязательного строкового столбца без вычислений или ветвлений. */
    public boolean readsRequiredColumn(String qualifiedName, String getter) {
        String file = qualifiedName.replace('.', '/') + ".class";
        classes.computeIfAbsent(file, this::parse);
        return requiredColumnGetters.contains(file + "#" + getter + "()Ljava/lang/String;");
    }

    public boolean requiredStringAttribute(String qualifiedName, String attribute) {
        String owner = qualifiedName.replace('.', '/');
        classes.computeIfAbsent(owner + ".class", this::parse);
        return requiredAttributes.contains(owner + "." + attribute + "Ljava/lang/String;");
    }

    public boolean equalsRequiresOwner(String qualifiedName) {
        String owner = qualifiedName.replace('.', '/');
        classes.computeIfAbsent(owner + ".class", this::parse);
        return checkedEquals.contains(owner);
    }

    private record Instruction(int opcode, int operand) {}

    private record Item(FlowValue value, SmtFormula.Term term) {}

    private Optional<Path> locate(List<Path> jars, String classFile) {
        for (Path jar : jars) {
            try (ClassFiles file = archives.open(jar)) {
                if (file.contains(classFile)) {
                    return Optional.of(jar);
                }
            } catch (IOException ignored) {
            }
        }
        return Optional.empty();
    }

    private Map<String, List<Instruction>> parse(String classFile) {
        String qualifiedName = classFile.substring(0, classFile.length() - ".class".length()).replace('/', '.');
        Optional<Path> path = libraryForClass.apply(qualifiedName);
        if (path.isEmpty()) {
            return Map.of();
        }
        try (ClassFiles source = archives.open(path.get())) {
            if (source.versioned(classFile)) {
                return Map.of();
            }
            byte[] data = source.read(classFile, 2_000_000);
            if (data == null) {
                return Map.of();
            }
            ClassReader reader = new ClassReader(data);
            if (!classFile.equals(reader.getClassName() + ".class")) {
                return Map.of();
            }
            String packageFile = classFile.substring(0, classFile.lastIndexOf('/') + 1) + "package-info.class";
            boolean packageMarked = packages.computeIfAbsent(new PackageInfo(path.get(), packageFile),
                    entryKey -> LibraryNullness.packageMarked(source, entryKey.name()));
            Map<String, List<Instruction>> result = new HashMap<>();
            reader.accept(
                    new ClassVisitor(ASM9) {
                        private final Set<String> fields = new HashSet<>();
                        private final Set<String> required = new HashSet<>();
                        private final Map<String, Code> columnReaders = new HashMap<>();
                        private boolean marked = packageMarked;

                        @Override
                        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                            marked = LibraryNullness.marked(descriptor, marked);
                            return null;
                        }

                        @Override
                        public FieldVisitor visitField(
                                int access, String name, String descriptor, String signature, Object value) {
                            if ((access & (ACC_STATIC | ACC_VOLATILE)) == 0) {
                                String field = reader.getClassName() + "." + name + descriptor;
                                fields.add(field);
                                if (descriptor.equals("Ljava/lang/String;")) {
                                    return new RequiredColumn(field, required);
                                }
                            }
                            return null;
                        }

                        @Override
                        public MethodVisitor visitMethod(
                                int access, String name, String descriptor, String signature, String[] exceptions) {
                            if ((access & (ACC_BRIDGE | ACC_SYNTHETIC)) != 0) {
                                return null;
                            }
                            boolean simple = (access & (ACC_ABSTRACT | ACC_NATIVE)) == 0
                                    && ((access & (ACC_STATIC | ACC_FINAL | ACC_PRIVATE)) != 0
                                            || (reader.getAccess() & ACC_FINAL) != 0);
                            Type[] parameters = Type.getArgumentTypes(descriptor);
                            for (Type p : parameters) {
                                if (p.getSize() != 1) {
                                    simple = false;
                                }
                            }
                            boolean getter = parameters.length == 0
                                    && (access & (ACC_ABSTRACT | ACC_NATIVE | ACC_STATIC)) == 0
                                    && !fields.isEmpty()
                                    && (descriptor.startsWith("()L") || descriptor.startsWith("()["));
                            BytecodeContracts.Code body = simple || getter
                                    ? new Code(
                                            simple ? result : null,
                                            name + descriptor,
                                            (access & ACC_STATIC) != 0 ? 0 : 1,
                                            getter ? fields : Set.of())
                                    : null;
                            boolean abstractGetter = (access & ACC_ABSTRACT) != 0
                                    && parameters.length == 0
                                    && name.length() > 3
                                    && name.startsWith("get")
                                    && Character.isUpperCase(name.charAt(3));
                            MethodVisitor visitor = new Metadata(
                                    body, classFile + "#" + name + descriptor, annotations, abstractGetter,
                                    new LibraryNullness(marked, descriptor), signature != null);
                            if (getter && body != null && !required.isEmpty() && descriptor.equals("()Ljava/lang/String;")) {
                                body.columnOwner = reader.getClassName();
                                columnReaders.put(name, body);
                            }
                            if (name.equals("equals") && descriptor.equals("(Ljava/lang/Object;)Z")
                                    && (access & ACC_STATIC) == 0) {
                                return new CheckedEquals(visitor, reader.getClassName(), checkedEquals::add);
                            }
                            return visitor;
                        }

                        @Override
                        public void visitEnd() {
                            requiredAttributes.addAll(required);
                            columnReaders.forEach((name, body) -> {
                                if (body.readsRequiredColumn(columnReaders, required)) {
                                    requiredColumnGetters.add(classFile + "#" + name + "()Ljava/lang/String;");
                                }
                            });
                        }
                    },
                    ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return Map.copyOf(result);
        } catch (RuntimeException | IOException ignored) {
            return Map.of();
        }
    }

    private static final class Code extends MethodVisitor {
        private final Map<String, List<Instruction>> output;
        private final String key;
        private final int offset;
        private final Set<String> fields;
        private final List<Instruction> instructions = new ArrayList<>();
        private boolean valid = true;
        private String readField;
        private String columnOwner;
        private String loadedProperty;
        private String delegate;

        public Code(Map<String, List<Instruction>> output, String key, int offset, Set<String> fields) {
            super(ASM9);
            this.output = output;
            this.key = key;
            this.offset = offset;
            this.fields = fields;
        }
        // Разрешаем перенос проверки null только для точной последовательности this.field.
        // Вызовы с изменением состояния, ветвлениями или чтением volatile сюда не попадают.
        public boolean readsField() {
            return valid
                    && instructions.size() == 3
                    && instructions.get(0).opcode == ALOAD
                    && instructions.get(0).operand == -1
                    && instructions.get(1).opcode == GETFIELD
                    && instructions.get(2).opcode == ARETURN;
        }

        private boolean readsRequiredColumn(Map<String, Code> methods, Set<String> required) {
            if (readsField()) {
                return required.contains(readField);
            }
            // EclipseLink заменяет this.field на this._persistence_get_field().
            // Проверяем фактическую реализацию делегата, включая проверку загруженности.
            if (delegate == null || !matches(ALOAD, INVOKEVIRTUAL, ARETURN)) {
                return false;
            }
            Code loader = methods.get(delegate);
            if (loader == null || loader.loadedProperty == null || loader.delegate != null
                    || !loader.matches(ALOAD, LDC, INVOKEVIRTUAL, ALOAD, GETFIELD, ARETURN)) {
                return false;
            }
            String field = columnOwner + "." + loader.loadedProperty + "Ljava/lang/String;";
            return delegate.equals("_persistence_get_" + loader.loadedProperty)
                    && field.equals(loader.readField) && required.contains(field);
        }

        private boolean matches(int... opcodes) {
            if (!valid || instructions.size() != opcodes.length) {
                return false;
            }
            for (int i = 0; i < opcodes.length; i++) {
                Instruction actual = instructions.get(i);
                if (actual.opcode != opcodes[i] || actual.opcode == ALOAD && actual.operand != -1) {
                    return false;
                }
            }
            return true;
        }

        private void emit(int op, int operand) {
            if (instructions.size() >= 24) {
                valid = false;
            }
            if (valid) {
                instructions.add(new Instruction(op, operand));
            }
        }

        @Override
        public void visitVarInsn(int op, int slot) {
            if (op == ALOAD && slot == 0 && !fields.isEmpty()) {
                emit(ALOAD, -1);
            } else if ((op == ILOAD || op == ALOAD) && slot >= offset) {
                emit(op, slot - offset);
            } else {
                valid = false;
            }
        }

        @Override
        public void visitInsn(int op) {
            if (op >= ICONST_M1 && op <= ICONST_5) {
                emit(BIPUSH, op - ICONST_0);
            } else if (operator(op) != null || op == INEG || op == ACONST_NULL || op == IRETURN || op == ARETURN) {
                emit(op, 0);
            } else {
                valid = false;
            }
        }

        @Override
        public void visitIntInsn(int op, int value) {
            if (op == BIPUSH || op == SIPUSH) {
                emit(BIPUSH, value);
            } else {
                valid = false;
            }
        }

        @Override
        public void visitLdcInsn(Object value) {
            if (value instanceof Integer n) {
                emit(BIPUSH, n);
            } else if (columnOwner != null && value instanceof String property) {
                loadedProperty = property;
                emit(LDC, 0);
            } else {
                valid = false;
            }
        }

        @Override
        public void visitJumpInsn(int op, Label target) {
            valid = false;
        }

        @Override
        public void visitTypeInsn(int op, String type) {
            valid = false;
        }

        @Override
        public void visitFieldInsn(int op, String owner, String name, String desc) {
            if (op == GETFIELD && fields.contains(owner + "." + name + desc)) {
                readField = owner + "." + name + desc;
                emit(op, 0);
            } else {
                valid = false;
            }
        }

        @Override
        public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) {
            if (op == INVOKEVIRTUAL && owner.equals(columnOwner)) {
                if (name.startsWith("_persistence_get_") && desc.equals("()Ljava/lang/String;")) {
                    delegate = name;
                    emit(op, 0);
                    return;
                }
                if (name.equals("_persistence_checkFetched") && desc.equals("(Ljava/lang/String;)V")) {
                    emit(op, 0);
                    return;
                }
            }
            valid = false;
        }

        @Override
        public void visitInvokeDynamicInsn(String n, String d, Handle h, Object... args) {
            valid = false;
        }

        @Override
        public void visitIincInsn(int index, int increment) {
            valid = false;
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
            valid = false;
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label def, Label... labels) {
            valid = false;
        }

        @Override
        public void visitLookupSwitchInsn(Label def, int[] keys, Label[] labels) {
            valid = false;
        }

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
            valid = false;
        }

        @Override
        public void visitEnd() {
            if (valid
                    && delegate == null && loadedProperty == null
                    && output != null
                    && !instructions.isEmpty()
                    && instructions.stream()
                            .noneMatch(i -> i.opcode == GETFIELD || i.opcode == ALOAD && i.operand < 0)) {
                output.put(key, List.copyOf(instructions));
            }
        }
    }

    public static Operator operator(int opcode) {
        return switch (opcode) {
            case IADD -> Operator.PLUS;
            case ISUB -> Operator.MINUS;
            case IMUL -> Operator.MULTIPLY;
            case IDIV -> Operator.DIVIDE;
            case IREM -> Operator.REMAINDER;
            case IAND -> Operator.BINARY_AND;
            case IOR -> Operator.BINARY_OR;
            case IXOR -> Operator.XOR;
            case ISHL -> Operator.LEFT_SHIFT;
            case ISHR -> Operator.SIGNED_RIGHT_SHIFT;
            case IUSHR -> Operator.UNSIGNED_RIGHT_SHIFT;
            default -> null;
        };
    }

    /** При вызове f(element) контракт T... относится к новому массиву, а не к переданному элементу. */
    public static Annotations adaptVarargs(MethodCallExpr call, JavassistMethodDeclaration method, Annotations meta) {
        int last = call.getArguments().size() - 1;
        if (last < 0 || !meta.nonNull().contains(last) && !meta.checked().contains(last)) {
            return meta;
        }
        try {
            synchronized (Types.class) {
                if (!method.hasVariadicParameter() || call.getArgument(last).isNullLiteralExpr()
                        || Types.resolve(call.getArgument(last)).filter(type -> type.isArray()
                                && method.getParam(last).getType().isAssignableBy(type)).isPresent()) {
                    return meta;
                }
            }
        } catch (RuntimeException | StackOverflowError unavailable) {
            // Если привязку последнего аргумента установить не удалось, сохраняем контракты остальных.
        }
        Set<Integer> required = new HashSet<>(meta.nonNull());
        Set<Integer> checked = new HashSet<>(meta.checked());
        required.remove(last);
        checked.remove(last);
        return new Annotations(meta.nullable(), meta.required(), Set.copyOf(required), meta.read(),
                meta.deprecated(), meta.pure(), Set.copyOf(checked));
    }

    private List<Instruction> resolve(MethodCallExpr call) {
        try {
            if (!(Types.bytecodeMethod(call).orElse(null) instanceof JavassistMethodDeclaration target)
                    || target.getNumberOfParams() != call.getArguments().size()) {
                return List.of();
            }
            String owner = target.declaringType().getQualifiedName();
            String packageName = target.declaringType().getPackageName();
            int prefix = packageName.isEmpty() ? 0 : packageName.length() + 1;
            String binary = owner.substring(0, prefix) + owner.substring(prefix).replace('.', '$');
            String file = binary.replace('.', '/') + ".class";
            String key = target.getName() + target.toDescriptor();
            Map<String, List<BytecodeContracts.Instruction>> methods = classes.computeIfAbsent(file, this::parse);
            Annotations meta = annotations.getOrDefault(file + "#" + key, Annotations.EMPTY);
            resolved.put(call, key.indexOf('[') < 0 ? meta : adaptVarargs(call, target, meta));
            return methods.getOrDefault(key, List.of());
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    public FlowValue evaluate(
            MethodCallExpr call, List<FlowValue> args, SmtFormula formulas, Map<String, String> types) {
        try {
            List<Instruction> code;
            synchronized (sites) {
                code = sites.computeIfAbsent(call, this::resolve);
            }
            if (code.isEmpty()) {
                return null;
            }
            ArrayDeque<BytecodeContracts.Item> stack = new ArrayDeque<Item>();
            for (Instruction insn : code) {
                int n = insn.operand;
                switch (insn.opcode) {
                    case ILOAD, ALOAD -> {
                        if (n >= args.size()) {
                            return null;
                        }
                        stack.push(new Item(args.get(n), formulas.read(call.getArgument(n), types)));
                    }
                    case BIPUSH -> stack.push(new Item(FlowValue.number(n, n), new SmtFormula.Literal(n, false)));
                    case ACONST_NULL -> stack.push(
                            new Item(FlowValue.nullValue("метод из JAR возвращает null", call), null));
                    case INEG, IADD, ISUB, IMUL, IDIV, IREM, IAND, IOR, IXOR, ISHL, ISHR, IUSHR -> {
                        Item b = stack.pop();
                        Item a = insn.opcode == INEG
                                ? new Item(FlowValue.number(0, 0), new SmtFormula.Literal(0, false))
                                : stack.pop();
                        if (!a.value.numeric() || !b.value.numeric()) {
                            return null;
                        }
                        Operator op = insn.opcode == INEG ? Operator.MINUS : operator(insn.opcode);
                        if ((op == Operator.DIVIDE || op == Operator.REMAINDER) && b.value.range().contains(0)) {
                            return null;
                        }
                        stack.push(new Item(
                                FlowValue.number(a.value.range().arithmetic(op, b.value.range())),
                                a.term == null || b.term == null
                                        ? null
                                        : new SmtFormula.Operation(a.term, op, b.term)));
                    }
                    case IRETURN, ARETURN -> {
                        if (stack.size() != 1 || insn != code.getLast()) {
                            return null;
                        }
                        Item result = stack.pop();
                        if (result.term != null
                                && insn.opcode == IRETURN
                                && call.getArguments().stream().allMatch(a -> a.isNameExpr() || a.isLiteralExpr())) {
                            formulas.known.put(call, result.term);
                        }
                        return result.value;
                    }
                    default -> {
                        return null;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Отсутствие типа, повреждённый код или неоднозначный вызов не дают контракта.
        }
        return null;
    }
}

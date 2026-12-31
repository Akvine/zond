package ru.akvine.zond.rules.support.javaapi;

import com.github.javaparser.ast.expr.Expression;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;
import org.springframework.asm.Type;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StandardOverloads;
import ru.akvine.zond.rules.support.javaapi.JdkMembers.Signature;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Сопоставляет вызов с иерархией именно целевой версии. В старом JDK могла подходить другая перегрузка. */
public final class ReleaseSymbols {
    private final ReleaseArchive archive;
    private final int release;
    private final Map<String, String> entries;
    private final Map<String, Header> headers = new HashMap<>();

    public ReleaseSymbols(ReleaseArchive archive, int release, Map<String, String> entries) {
        this.archive = archive;
        this.release = release;
        this.entries = entries;
    }

    public int release() {
        return release;
    }

    public boolean missing(Class<?> type) {
        Class<?> component = type;
        while (component.isArray()) {
            component = component.componentType();
        }
        return !component.isPrimitive() && component.getName().startsWith("java.")
                && !entries.containsKey(Type.getInternalName(component));
    }

    public boolean available(Class<?> owner, String name, boolean typeAccess, List<Signature> possible,
                             List<Expression> arguments, List<JdkType> values) {
        if (owner.isArray() || owner.isPrimitive() || !owner.getName().startsWith("java.")) {
            return true;
        }
        String root = Type.getInternalName(owner);
        if (!entries.containsKey(root)) {
            return false;
        }
        Set<String> visited = new HashSet<>();
        List<String> queue = new ArrayList<>();
        queue.add(root);
        for (int i = 0; i < queue.size(); i++) {
            String type = queue.get(i);
            if (!visited.add(type)) {
                continue;
            }
            Header header = header(type);
            if (header == null) {
                return true;
            }
            boolean inherited = !type.equals(root);
            for (Method method : header.methods.getOrDefault(name, List.of())) {
                if (typeAccess && !method.isStatic() && !JdkMembers.CONSTRUCTOR.equals(name)
                        || inherited && header.contract && method.isStatic()) {
                    continue;
                }
                if (arguments == null || method.accepts(possible, arguments, values)) {
                    return true;
                }
            }
            if (!JdkMembers.CONSTRUCTOR.equals(name)) {
                queue.addAll(header.parents);
            }
        }
        return false;
    }

    public Header header(String internal) {
        if (headers.containsKey(internal)) {
            return headers.get(internal);
        }
        String entry = entries.get(internal);
        if (entry == null) {
            return null;
        }
        try {
            ClassReader reader = archive.reader(entry);
            Header header = new Header(reader);
            reader.accept(header, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            headers.put(internal, header);
            return header;
        } catch (IOException | IllegalArgumentException invalid) {
            headers.put(internal, null);
            return null;
        }
    }

    public static final class Header extends ClassVisitor {
        private final List<String> parents = new ArrayList<>();
        private final Map<String, List<Method>> methods = new HashMap<>();
        private final boolean contract;

        public Header(ClassReader source) {
            super(Opcodes.ASM9);
            contract = (source.getAccess() & Opcodes.ACC_INTERFACE) != 0;
            if (source.getSuperName() != null) {
                parents.add(source.getSuperName());
            }
            parents.addAll(List.of(source.getInterfaces()));
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] errors) {
            if ((access & Opcodes.ACC_PUBLIC) != 0) {
                methods.computeIfAbsent(name, ignored -> new ArrayList<>()).add(new Method(
                        List.of(Type.getArgumentTypes(descriptor)), (access & Opcodes.ACC_VARARGS) != 0,
                        (access & Opcodes.ACC_STATIC) != 0));
            }
            return null;
        }
    }

    public record Method(List<Type> parameters, boolean variable, boolean isStatic) {
        public boolean accepts(List<Signature> possible, List<Expression> arguments, List<JdkType> values) {
            int count = values.size();
            if (variable ? count < parameters.size() - 1 : count != parameters.size()) {
                return false;
            }
            for (Signature signature : possible) {
                if (sameParameters(signature) && (!signature.executable().isVarArgs() || variable)) {
                    return true;
                }
            }
            return count == parameters.size() && compatible(arguments, values, false)
                    || variable && compatible(arguments, values, true);
        }

        public boolean sameParameters(Signature signature) {
            if (parameters.size() != signature.parameters().size()) {
                return false;
            }
            for (int index = 0; index < parameters.size(); index++) {
                if (!parameters.get(index).equals(Type.getType(signature.parameters().get(index)))) {
                    return false;
                }
            }
            return true;
        }

        public boolean compatible(List<Expression> arguments, List<JdkType> values, boolean spread) {
            for (int index = 0; index < values.size(); index++) {
                int last = parameters.size() - 1;
                JdkType type = parameter(parameters.get(Math.min(last, index)));
                if (type == null) {
                    continue;
                }
                if (spread && index >= last) {
                    type = type.component();
                }
                if (!JavaConversions.argument(values.get(index), type)) {
                    return false;
                }
                if (type != null && values.get(index) == null) {
                    Expression value = Nodes.unwrap(arguments.get(index));
                    if ((value.isLambdaExpr() || value.isMethodReferenceExpr()) && !type.raw().isInterface()) {
                        return false;
                    }
                }
            }
            return true;
        }

        public static JdkType parameter(Type input) {
            boolean array = input.getSort() == Type.ARRAY;
            Type element = array ? input.getElementType() : input;
            String name = element.getClassName();
            Class<?> type = element.getSort() == Type.OBJECT ? JdkClasses.platform(name.replace('$', '.'))
                    : StandardOverloads.named(name);
            return type == null ? null : JdkType.of(type).array(array ? input.getDimensions() : 0);
        }
    }
}

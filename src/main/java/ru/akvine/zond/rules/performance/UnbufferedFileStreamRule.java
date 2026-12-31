package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * new ObjectInputStream(new FileInputStream(file)), new GZIPOutputStream(new FileOutputStream(file)):
 * обертка читает и пишет по несколько байт, а файловый поток под ней каждую такую порцию отдает операционной
 * системе отдельным вызовом. Между ними нужен BufferedInputStream / BufferedOutputStream.
 */
@Component
public class UnbufferedFileStreamRule extends AbstractRule implements ProjectRule {
    // Обертки, которые обращаются к нижнему потоку мелкими порциями: по полю, по байту или блоками по 512 байт
    private static final Pattern SMALL_PORTIONS = Pattern.compile(
            "(Object|Data)(Input|Output)Stream|PrintStream"
                    + "|(GZIP|Zip|Jar|Inflater|Deflater)(Input|Output)Stream|GzipCompressor(Input|Output)Stream");
    // new GZIPInputStream(in, 65536): размер своего буфера задан явно
    private static final Pattern SIZED = Pattern.compile("GZIP|Inflater|Deflater");
    private static final String INPUT = "Input";

    @Override
    public String code() {
        return RuleCodes.UNBUFFERED_FILE_STREAM_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет файловые потоки без буфера под обертками, которые читают и пишут мелкими"
                + " порциями: ObjectInputStream, DataOutputStream, PrintStream, GZIPOutputStream";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> violations = new ArrayList<>();
        IoExecutions executions = null;
        DataSteps steps = explainPaths() ? new DataSteps(sources) : null;
        for (SourceFile file : sources) {
            for (ObjectCreationExpr wrapper : file.nodesOf(ObjectCreationExpr.class)) {
                String type = wrapper.getType().getNameAsString();
                if (!SMALL_PORTIONS.matcher(type).matches() || wrapper.getArguments().isEmpty()
                        || hasOwnBufferSize(wrapper) || !standard(wrapper, type) || !RepeatedExecutions.active(wrapper)
                        || TestClasses.isFixture(file, wrapper)) {
                    continue;
                }
                if (executions == null) {
                    executions = new IoExecutions(sources, 0);
                }
                IoExecutions.Proof proof = executions.wrapper(wrapper.getArgument(0));
                if (proof == null || !proof.origin().kind().rawFileStream()
                        || !proof.origin().kind().accepts(!type.contains(INPUT))) {
                    continue;
                }
                Violation finding = violation(file, wrapper, "'" + type + "' обращается к файловому потоку '"
                        + proof.origin().label() + "' напрямую. При небольших блоках проверьте выигрыш от буферизации через "
                        + (type.contains(INPUT) ? "BufferedInputStream" : "BufferedOutputStream") + ".");
                if (steps != null) {
                    proof.describe(steps, wrapper, true);
                    finding = steps.finish(finding);
                }
                violations.add(finding);
            }
        }
        return violations;
    }

    public static boolean standard(ObjectCreationExpr wrapper, String type) {
        String namespace;
        if (type.startsWith("Object") || type.startsWith("Data") || type.equals("PrintStream")) {
            namespace = "java.io.";
        } else if (type.startsWith("Jar")) {
            namespace = "java.util.jar.";
        } else if (type.startsWith("GzipCompressor")) {
            namespace = "org.apache.commons.compress.compressors.gzip.";
        } else {
            namespace = "java.util.zip.";
        }
        return wrapper.getAnonymousClassBody().isEmpty() && LibraryTypes.compatible(wrapper.getType(), namespace + type);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    public boolean hasOwnBufferSize(ObjectCreationExpr wrapper) {
        if (wrapper.getArguments().size() < 2 || !SIZED.matcher(wrapper.getType().getNameAsString()).find()) {
            return false;
        }
        Expression second = wrapper.getArgument(1);
        return !second.isBooleanLiteralExpr() && !second.isObjectCreationExpr();
    }
}

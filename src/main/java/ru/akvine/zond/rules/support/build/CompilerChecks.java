package ru.akvine.zond.rules.support.build;

import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.files.JavaCompilation;
import ru.akvine.zond.rules.files.JavaCompilation.Level;
import ru.akvine.zond.rules.files.JavaVersions;
import ru.akvine.zond.rules.support.Review;

/** Выбирает одну первичную причину отказа javac. Значение release исключает пару source/target. */
public final class CompilerChecks {
    public enum Kind {
        TOOLCHAIN, SOURCE
    }

    private CompilerChecks() {
    }

    public static void inspect(Review scan, Kind kind) {
        JavaVersions versions = JavaVersions.of(scan.context());
        scan.files(TextFileType.GRADLE).forEach(file -> check(scan, file, versions.build(file), kind));
    }

    private static void check(Review scan, TextFile file, JavaCompilation build, Kind kind) {
        Level requested = build.release().declared() ? build.release() : highest(build);
        int compiler = build.toolchain().value();
        if (compiler > 0 && requested.value() > compiler) {
            if (kind == Kind.TOOLCHAIN) {
                scan.report(file.path(), requested.line(), "Для компиляции требуется Java " + requested.value()
                        + ", а toolchain выбирает JDK " + compiler
                        + ". Укажите совместимый release или более новый компилятор.");
            }
            return;
        }
        if (kind == Kind.SOURCE && !build.release().declared() && build.target().value() > 0
                && build.source().value() > build.target().value()) {
            scan.report(file.path(), build.target().line(), "Уровень исходного кода " + build.source().value()
                    + " выше целевой версии " + build.target().value()
                    + ". Согласуйте sourceCompatibility и targetCompatibility или задайте options.release.");
        }
    }

    private static Level highest(JavaCompilation build) {
        return build.source().value() > build.target().value() ? build.source() : build.target();
    }
}

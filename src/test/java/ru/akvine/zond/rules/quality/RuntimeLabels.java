package ru.akvine.zond.rules.quality;

import ru.akvine.zond.rules.quality.MutationPrograms.Program;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Ожидаемые метки вычисляет запущенный код. Проверка мутации независима от результатов правил. */
public final class RuntimeLabels {
    private static final Path OBSERVER = Path.of("src/test/resources/accuracy/mutations/Counter.java");

    public record Sample(int size, long count) {
        public boolean positive(String family) {
            long expected = switch (family) {
                case "lookup" -> (long) size * size;
                case "privacy" -> 1;
                default -> size;
            };
            if (count != expected && count != 0 && !(family.equals("jdbc") && count == 1)) {
                throw new IllegalStateException("Нет однозначной метки " + family + " для " + this);
            }
            return count == expected;
        }
    }

    private RuntimeLabels() {
    }

    public static AccuracyCorpus generate(Path work) throws IOException, InterruptedException {
        Path root = work.toAbsolutePath().normalize();
        Path source = Files.createDirectories(root.resolve("source/probes"));
        Path classes = Files.createDirectory(root.resolve("classes"));
        List<String> options = new ArrayList<>(List.of("--release", "21", "-proc:none", "-encoding", "UTF-8",
                "-classpath", classes.toString(), "-d", classes.toString(), OBSERVER.toString()));
        List<Program> programs = MutationPrograms.generate();
        List<String> manifest = new ArrayList<>();
        for (Program program : programs) {
            Path file = Files.writeString(source.resolve(program.id() + ".java"), program.source());
            manifest.add(program.id() + " " + program.family());
            options.add(file.toString());
        }
        Files.writeString(root.resolve("programs.txt"), String.join("\n", manifest) + "\n");
        if (ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new)) != 0) {
            throw new IllegalStateException("Не удалось скомпилировать контрольные программы");
        }
        Path output = execute(root, classes);
        Map<String, List<Sample>> counts = read(output);
        List<String> labels = new ArrayList<>();
        labels.add(AccuracyCorpus.HEADER);
        if (counts.size() != programs.size()) {
            throw new IllegalStateException("Часть контрольных программ не запущена");
        }
        for (Program program : programs) {
            List<Sample> samples = counts.getOrDefault(program.id(), List.of());
            if (!samples.stream().map(Sample::size).toList().equals(List.of(37, 127, 263))
                    || samples.stream().anyMatch(sample -> sample.positive(program.family()) != program.mutated())) {
                throw new IllegalStateException("Не подтвердилась мутация " + program.id() + " " + samples);
            }
            boolean positive = samples.getFirst().positive(program.family());
            String counters = samples.stream().map(sample -> Long.toString(sample.count())).collect(Collectors.joining("/"));
            labels.add(String.join("\t", program.id(), program.family(), program.file(), program.pattern().rules(),
                    positive ? "1" : "0", counters));
        }
        Files.writeString(root.resolve("cases.tsv"), String.join("\n", labels) + "\n");
        return AccuracyCorpus.load(root);
    }

    public static Path execute(Path root, Path classes) throws IOException, InterruptedException {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path output = root.resolve("counts.csv");
        Process process = new ProcessBuilder(java.toString(), "-Xmx128m", "-XX:ActiveProcessorCount=2",
                "-cp", classes.toString(), "probes.Counter").directory(root.toFile())
                .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IllegalStateException("Ошибка или тайм-аут измерения контрольных программ");
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
        return output;
    }

    public static Map<String, List<Sample>> read(Path output) throws IOException {
        Map<String, List<Sample>> counts = new LinkedHashMap<>();
        for (String line : Files.readAllLines(output)) {
            String[] row = line.split(",");
            counts.computeIfAbsent(row[0], ignored -> new ArrayList<>())
                    .add(new Sample(Integer.parseInt(row[1]), Long.parseLong(row[2])));
        }
        return counts;
    }
}

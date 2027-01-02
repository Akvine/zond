package ru.akvine.zond.loaders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/** Разница двух зафиксированных деревьев. Файлы задаются относительно каталога сканирования. */
public record GitComparison(String branch, String base, String commit, String ancestor, Set<Path> files) {
    public GitComparison {
        files = Set.copyOf(files);
    }

    public static GitComparison between(Path target, String selected, String since) {
        return between(target, selected, since, false);
    }

    public static GitComparison between(Path target, String selected, String since, boolean withDeletions) {
        String branch = GitBranches.validate(selected);
        GitBranches.References refs = GitBranches.references(target).orElseThrow(() ->
                new IllegalArgumentException("Для проверки ветки нужна рабочая копия Git и установленный Git."));
        String commit = refs.commits().get(branch);
        if (commit == null) {
            throw new IllegalArgumentException("В проекте нет ветки Git «" + branch + "». Проверьте список веток.");
        }
        String base = GitChangedFiles.validate(since);
        if (base.isEmpty()) {
            base = GitBranches.suggestBase(refs.catalog(), branch);
        }
        if (base.isEmpty() || base.equals(branch)) {
            throw new IllegalArgumentException("Выберите отдельную базу для ветки «" + branch
                    + "» в настройках или задайте --changed-since.");
        }
        Path directory = GitBranches.directoryOf(target);
        String from = resolve(directory, refs, base);
        // До конца проверки обращаемся только по хешам. Даже если ссылки сдвинутся, diff и файлы совпадут.
        String ancestor = GitCommand.run(directory, "merge-base", from, commit)
                .map(String::trim).filter(hash -> !hash.isEmpty())
                .orElseThrow(() -> new IllegalArgumentException("Git не нашёл общего предка ветки и базы. "
                        + "Проверьте выбранные ветки и полноту локальной истории."));
        String names = GitCommand.run(directory, "diff", "--no-ext-diff", "--no-textconv", "--no-renames",
                        "--relative", "--name-only", "-z", withDeletions ? "--diff-filter=AMDT" : "--diff-filter=AMT",
                        ancestor, commit, "--", ".")
                .orElseThrow(() -> new IllegalStateException("Не удалось прочитать изменения ветки Git."));
        Set<Path> files = new LinkedHashSet<>();
        boolean singleFile = Files.isRegularFile(target);
        for (String name : names.split("\0")) {
            if (name.isEmpty()) {
                continue;
            }
            Path relative = Path.of(name);
            if (relative.isAbsolute() || !relative.normalize().equals(relative) || relative.startsWith("..")) {
                throw new IllegalStateException("Git вернул путь за пределами проекта.");
            }
            if (!singleFile || target.getFileName().equals(relative)) {
                files.add(relative);
            }
        }
        return new GitComparison(branch, base, commit, ancestor, files);
    }

    public static String resolve(Path directory, GitBranches.References refs, String base) {
        String branchTip = refs.commits().get(base);
        if (branchTip != null) {
            return branchTip;
        }
        return GitCommand.run(directory, "rev-parse", "--verify", "--quiet", "--end-of-options", base + "^{commit}")
                .map(String::trim).filter(hash -> !hash.isEmpty())
                .orElseThrow(() -> new IllegalArgumentException("Git не нашёл ветку, тег или коммит «" + base + "»."));
    }

    public String description() {
        return "Ветка Git «" + branch + "» (" + commit.substring(0, 12) + "), база «" + base
                + "», общий предок " + ancestor.substring(0, 12) + ".";
    }
}

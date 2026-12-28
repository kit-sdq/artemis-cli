package edu.kit.kastel.artemiscli;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import edu.kit.kastel.sdq.artemis4j.grading.CorrectionRound;
import edu.kit.kastel.sdq.artemis4j.grading.PackedAssessment;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingExercise;
import edu.kit.kastel.sdq.artemis4j.grading.penalty.GradingConfig;
import edu.kit.kastel.sdq.artemis4j.ArtemisNetworkException;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Objects;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@CommandLine.Command(name = "export-assessments", mixinStandardHelpOptions = true,
    description = "Exports the annotations of all assessments of a programming exercise. Requires instructor permissions.")
public class ExportAssessmentsCommand implements Command {
    private static final String PREFIX_FORMAT = "%-10s  %-12s  %-12s  %-6s  %s%n";

    @CommandLine.ParentCommand
    private Main parent;

    @CommandLine.Option(names = {"--exercise"}, description = "The id, name or short name of the exercise.", required = true)
    private String exerciseName;

    @CommandLine.Option(names = {"--config"}, description = "The grading config of the exercise.", required = true)
    private Path configFile;

    @CommandLine.Option(names = {"--student"}, description = "Only export assessments of this student. Either the username, the artemis id or a part of the name.")
    private String student;

    @CommandLine.Option(names = {"--review"}, description = "Only export assessments that have been changed in a review, i.e. that have suppressed annotations.")
    private boolean onlyReview;

    @CommandLine.Option(names = {"--diff"}, description = "Only export annotations that differ from the previous round: the second round is compared with the first, with --review the review is compared with the second round.")
    private boolean diff;

    @CommandLine.Mixin
    private OutputOptions output;

    // one row per annotation, the annotation is unwrapped to keep the output flat for CSV
    record ExportRow(
        long assessmentId,
        String studentLogin,
        String assessorLogin,
        CorrectionRound round,
        @JsonUnwrapped ShowAssessmentCommand.AnnotationRow annotation
    ) {
        Stream<String> logins() {
            return Stream.of(this.studentLogin, this.assessorLogin, this.annotation.createdBy(), this.annotation.suppressedBy());
        }
    }

    @Override
    public void execute() throws Exception {
        var course = this.parent.course();
        ProgrammingExercise exercise = ArtemisUtil.findExercise(course, this.exerciseName);
        GradingConfig config = GradingConfig.readFromString(Files.readString(this.configFile), exercise);

        var assessments = ShowAssessmentCommand.manualAssessments(exercise, config)
            .collect(Collectors.toMap(assessment -> assessment.result().id(), Function.<PackedAssessment>identity()));
        // with a review config, only the assessments of the review round can be opened
        var selected = ListAssessmentsCommand.findRows(course, exercise, this.student, this.onlyReview).stream()
            .filter(row -> assessments.containsKey(row.assessmentId()))
            .toList();

        List<ExportRow> rows = new ArrayList<>();
        for (int i = 0; i < selected.size(); i++) {
            var row = selected.get(i);
            System.err.printf("Loading assessment %d/%d%n", i + 1, selected.size());

            for (var annotation : ShowAssessmentCommand.annotationRows(assessments.get(row.assessmentId()), config, this.diff, this.onlyReview)) {
                rows.add(new ExportRow(row.assessmentId(), row.studentLogin(), row.assessorLogin(), row.round(), annotation));
            }
        }

        Function<List<ExportRow>, String> toText = ExportAssessmentsCommand::toTable;
        if (this.diff) {
            var users = ArtemisUtil.describeUsers(course, rows.stream().flatMap(ExportRow::logins));
            toText = changes -> toDiff(changes, users);
        }
        this.output.write(rows, ExportRow.class, toText);
    }

    /**
     * Formats changes, grouped by assessment and rating group. All rows must have a change.
     */
    static String toDiff(List<ExportRow> rows, Map<String, String> users) {
        if (rows.isEmpty()) {
            return "No changed annotations.%n".formatted();
        }

        return rows.stream()
            .collect(Collectors.groupingBy(ExportRow::assessmentId, LinkedHashMap::new, Collectors.toList()))
            .values()
            .stream()
            .map(assessment -> formatAssessment(assessment, users))
            .collect(Collectors.joining(System.lineSeparator()));
    }

    private static String toTable(List<ExportRow> rows) {
        // the annotation columns are the same as in show-assessment, the first line is the header
        List<String> annotationLines = ShowAssessmentCommand.toTable(rows.stream().map(ExportRow::annotation).toList())
            .lines()
            .toList();
        String header = PREFIX_FORMAT.formatted("ASSESSMENT", "STUDENT", "ASSESSOR", "ROUND", annotationLines.getFirst());

        return header + IntStream.range(0, rows.size())
            .mapToObj(i -> {
                ExportRow row = rows.get(i);
                return PREFIX_FORMAT.formatted(row.assessmentId(), row.studentLogin(), row.assessorLogin(), row.round(), annotationLines.get(i + 1));
            })
            .collect(Collectors.joining());
    }

    private static String formatAssessment(List<ExportRow> assessment, Map<String, String> users) {
        ExportRow first = assessment.getFirst();
        var rows = assessment.stream().map(ExportRow::annotation).toList();
        Map<String, List<ShowAssessmentCommand.AnnotationRow>> groups = rows.stream()
            .collect(Collectors.groupingBy(ShowAssessmentCommand.AnnotationRow::ratingGroup, LinkedHashMap::new, Collectors.toList()));
        double total = groups.values().stream().mapToDouble(group -> group.getFirst().groupPointsChange()).sum();

        // the header is framed, to make it easy to see where the next assessment starts
        String rule = "=".repeat(80);
        StringBuilder text = new StringBuilder("%s%n%s   assessment %d   assessed by %s   %s%n%s%n"
            .formatted(rule, users.getOrDefault(first.studentLogin(), first.studentLogin()), first.assessmentId(),
                users.getOrDefault(first.assessorLogin(), first.assessorLogin()), describeChange(total), rule));
        // the columns are only as wide as needed for this assessment
        int typeWidth = rows.stream().mapToInt(row -> row.mistakeType().length()).max().orElse(1);
        int locationWidth = rows.stream().mapToInt(row -> (row.filePath() + ":" + row.lines()).length()).max().orElse(1);
        String annotationFormat = "  %c %-" + typeWidth + "s  %-" + locationWidth + "s  %s";

        groups.forEach((name, group) -> {
            double before = group.getFirst().groupPointsBefore();
            double change = group.getFirst().groupPointsChange();
            String points = change == 0
                ? "no change (%s)".formatted(before)
                : "%s (was %s, now %s)".formatted(describeChange(change), before, round(before + change));
            text.append("%n%s: %s%n".formatted(name, points));

            for (var row : group) {
                char symbol = switch (row.change()) {
                    case ADDED -> '+';
                    case REMOVED, SUPPRESSED -> '-';
                    case EDITED -> '~';
                };
                String score = row.customScore() == null ? "" : "(%s) ".formatted(row.customScore());
                String message = Objects.toString(row.customMessage(), "").replaceAll("\\R", " ");
                String location = row.filePath() + ":" + row.lines();
                text.append(annotationFormat.formatted(symbol, row.mistakeType(), location, score + message).stripTrailing())
                    .append(System.lineSeparator());

                String creator = Objects.toString(row.createdBy(), "unknown");
                text.append("    created by %s, %s".formatted(users.getOrDefault(creator, creator), row.source()));
                if (row.suppressedBy() != null) {
                    text.append("; suppressed by ").append(users.getOrDefault(row.suppressedBy(), row.suppressedBy()));
                }
                text.append(System.lineSeparator());
            }
        });

        return text.toString();
    }

    private static String describeChange(double change) {
        double rounded = round(change);

        return rounded == 0 ? "no change" : (rounded > 0 ? "+" : "") + rounded + " points";
    }

    private static double round(double points) {
        return Math.round(points * 100) / 100.0;
    }
}

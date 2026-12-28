package edu.kit.kastel.artemiscli;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import edu.kit.kastel.sdq.artemis4j.grading.CorrectionRound;
import edu.kit.kastel.sdq.artemis4j.grading.PackedAssessment;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingExercise;
import edu.kit.kastel.sdq.artemis4j.grading.penalty.GradingConfig;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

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

    @CommandLine.Mixin
    private OutputOptions output;

    // one row per annotation, the annotation is unwrapped to keep the output flat for CSV
    private record ExportRow(
        long assessmentId,
        String studentLogin,
        String assessorLogin,
        CorrectionRound round,
        @JsonUnwrapped ShowAssessmentCommand.AnnotationRow annotation
    ) {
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

            for (var annotation : ShowAssessmentCommand.annotationRows(assessments.get(row.assessmentId()), config)) {
                rows.add(new ExportRow(row.assessmentId(), row.studentLogin(), row.assessorLogin(), row.round(), annotation));
            }
        }

        this.output.write(rows, ExportRow.class, ExportAssessmentsCommand::toTable);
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
}

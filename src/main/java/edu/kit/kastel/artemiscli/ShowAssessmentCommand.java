package edu.kit.kastel.artemiscli;

import edu.kit.kastel.sdq.artemis4j.ArtemisNetworkException;
import edu.kit.kastel.sdq.artemis4j.client.AnnotationSource;
import edu.kit.kastel.sdq.artemis4j.grading.Annotation;
import edu.kit.kastel.sdq.artemis4j.grading.PackedAssessment;
import edu.kit.kastel.sdq.artemis4j.grading.ProgrammingExercise;
import edu.kit.kastel.sdq.artemis4j.grading.UserIdentifier;
import edu.kit.kastel.sdq.artemis4j.grading.location.LineColumn;
import edu.kit.kastel.sdq.artemis4j.grading.metajson.AnnotationMappingException;
import edu.kit.kastel.sdq.artemis4j.grading.penalty.GradingConfig;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@CommandLine.Command(name = "show-assessment", mixinStandardHelpOptions = true,
    description = "Shows the annotations of an assessment of a programming exercise. Requires instructor permissions.")
public class ShowAssessmentCommand implements Command {
    private static final String ROW_FORMAT = "%-25s  %-50s  %-9s  %-19s  %-12s  %-13s  %-40s  %s%n";

    @CommandLine.ParentCommand
    private Main parent;

    @CommandLine.Option(names = {"--exercise"}, description = "The id, name or short name of the exercise.", required = true)
    private String exerciseName;

    @CommandLine.Option(names = {"--config"}, description = "The grading config of the exercise.", required = true)
    private Path configFile;

    @CommandLine.Parameters(index = "0", description = "The id of the assessment, as shown by list-assessments.")
    private long assessmentId;

    @CommandLine.Mixin
    private OutputOptions output;

    record AnnotationRow(
        String uuid,
        String mistakeType,
        String filePath,
        // lines and columns start at 1, the columns are null if the whole line is annotated
        int startLine,
        Integer startColumn,
        int endLine,
        Integer endColumn,
        AnnotationSource source,
        String createdBy,
        // will be null if the annotation is not suppressed
        String suppressedBy,
        String customMessage,
        Double customScore,
        List<String> classifiers,
        Integer annotationLimit
    ) {
        private static AnnotationRow of(Annotation annotation) {
            LineColumn start = annotation.getLocation().start();
            LineColumn end = annotation.getLocation().end();

            return new AnnotationRow(
                annotation.getUUID(),
                annotation.getMistakeType().getId(),
                annotation.getFilePath(),
                annotation.getDisplayLine(),
                start.column().map(column -> column + 1).orElse(null),
                end.line() + 1,
                end.column().map(column -> column + 1).orElse(null),
                annotation.getSource(),
                annotation.getCreator().map(UserIdentifier::toString).orElse(null),
                annotation.getSuppressor().map(UserIdentifier::toString).orElse(null),
                annotation.getCustomMessage().orElse(null),
                annotation.getCustomScore().orElse(null),
                annotation.getClassifiers(),
                annotation.getAnnotationLimit().orElse(null)
            );
        }
    }

    @Override
    public void execute() throws Exception {
        ProgrammingExercise exercise = ArtemisUtil.findExercise(this.parent.course(), this.exerciseName);
        GradingConfig config = GradingConfig.readFromString(Files.readString(this.configFile), exercise);

        List<AnnotationRow> rows = annotationRows(this.findAssessment(exercise, config), config);

        this.output.write(rows, AnnotationRow.class, ShowAssessmentCommand::toTable);
    }

    static List<AnnotationRow> annotationRows(PackedAssessment assessment, GradingConfig config)
        throws ArtemisNetworkException, AnnotationMappingException {
        return assessment.openWithoutLock(config)
            .getAnnotations(true)
            .stream()
            .sorted(Comparator.comparing(Annotation::getLocation))
            .map(AnnotationRow::of)
            .toList();
    }

    static Stream<PackedAssessment> manualAssessments(ProgrammingExercise exercise, GradingConfig config) throws ArtemisNetworkException {
        return exercise.fetchAllSubmissions().stream()
            // artemis4j requires the review round for review configs
            .flatMap(submission -> config.isReview()
                ? Stream.of(submission.getReviewAssessment())
                : Stream.of(submission.getFirstRoundAssessment(), submission.getSecondRoundAssessment()))
            .filter(Objects::nonNull);
    }

    private PackedAssessment findAssessment(ProgrammingExercise exercise, GradingConfig config) throws ArtemisNetworkException {
        return manualAssessments(exercise, config)
            .filter(assessment -> assessment.result().id() == this.assessmentId)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Failed to find the assessment %d in '%s'".formatted(this.assessmentId, exercise.getTitle())));
    }

    static String toTable(List<AnnotationRow> rows) {
        String header = ROW_FORMAT.formatted("TYPE", "FILE", "LINES", "SOURCE", "CREATED BY", "SUPPRESSED BY", "MESSAGE", "SCORE");

        return header + rows.stream()
            .map(row -> ROW_FORMAT.formatted(
                row.mistakeType(),
                row.filePath(),
                row.startLine() == row.endLine() ? row.startLine() : row.startLine() + "-" + row.endLine(),
                row.source(),
                Objects.toString(row.createdBy(), "-"),
                Objects.toString(row.suppressedBy(), "-"),
                // line breaks would break the table
                Objects.toString(row.customMessage(), "-").replaceAll("\\R", " "),
                Objects.toString(row.customScore(), "-")
            ))
            .collect(Collectors.joining());
    }
}

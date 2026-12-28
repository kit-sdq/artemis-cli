# artemis-cli

A CLI tool for artemis that implements common use-cases
that require interaction with the artemis API.


## Features

The tool supports the following use-cases:
- [x] Clone one or more programming submission
- [x] Automatically grade valid text submissions that match a given regex
- [x] List currently locked submissions
- [x] Unlock all or specific locked submissions
- [x] List repository urls for users/submissions
- [x] List the manual assessments of an exercise
- [x] Show the annotations of an assessment

## Building

To build the tool, run the following command:

```bash
$ mvn clean package
```
in the root directory.

The jar will be at `target/artemis-cli.jar`.

## Automatically grading text submissions

The program supports grading text submissions programmatically.
For example like this:
```bash
$ java -jar artemis-cli --course=1 --password=abc123 --username=uxxxx grade-text --exercise=12 --tries=20 --command="python validate_submission.py"
```

The command will then be invoked for each submission where the command is passed
the submission text through stdin, and is expected to output the result of the
evaluation to stderr.

The output must have the following format:
```
{points} - {message}
```
For example the program could print
```
1.0 - The output is correct.
```

Then the script will give the user one point and submit the assessment
with the provided message.

For some assignments it is impossible to predict all possible valid submissions,
therefore your program can do the following:
- exit with code 0 and no output on stdout (this will skip the assessment of that submission)
- exits with any other code will throw an exception
- stdout of the command will be printed by the CLI

If the script lands in a loop or does not finish, it will be terminated after 30 seconds.

An example script can be found in the root of the repository, it is called
`validate_submission.py`.

## Listing assessments

The manual assessments of a programming or text exercise can be listed like this (requires instructor permissions):
```bash
$ java -jar artemis-cli.jar --course=1 --password=abc123 --username=uxxxx list-assessments --exercise=12 --student=uabcd
```

The `--student` option is optional and accepts the username, the artemis id or a part of the name.
With `--review` only the assessments that have been changed in a review (that have suppressed annotations) are listed.

With `--format=json` or `--format=csv` the assessments can be exported, and `--output=<file>` writes them into a file instead of stdout.

## Showing an assessment

The annotations of an assessment of a programming exercise can be shown like this, where `1234` is the assessment id from `list-assessments`:
```bash
$ java -jar artemis-cli.jar --course=1 --password=abc123 --username=uxxxx show-assessment --exercise=12 --config=config.json 1234
```

It supports `--format` and `--output` like `list-assessments`.

## Exporting assessments

The annotations of many assessments can be exported at once, with one row per annotation. For example all assessments that have been changed in a review:
```bash
$ java -jar artemis-cli.jar --course=1 --password=abc123 --username=uxxxx export-assessments --exercise=12 --config=config.json --review --format=csv --output=reviews.csv
```

It supports the `--student` and `--review` options of `list-assessments`.

With `--diff` (also available for `show-assessment`) only the differences to the previous round are included: the second round is compared with the first, and with `--review` the review is compared with the second round.

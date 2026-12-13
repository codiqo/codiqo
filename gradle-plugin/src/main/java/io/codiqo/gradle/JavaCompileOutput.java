package io.codiqo.gradle;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.collect.Iterators;
import com.google.common.collect.Lists;
import com.google.common.collect.PeekingIterator;
import com.google.common.primitives.Ints;

import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.submit.outcome.CompileFailures;
import lombok.experimental.UtilityClass;

/**
 * The compile errors in the message of a JavaCompile task's CompilationFailedException. Gradle 8.14.1 and 9.9.3 put
 * javac's whole output below the line "Compilation failed; see the compiler output below.": each diagnostic as
 * {@code /abs/path/Foo.java:7: error: cannot find symbol}, the source line and a caret under the position, then the
 * message's further lines indented ({@code symbol:}, {@code location:}, {@code required:}, {@code found:},
 * {@code reason:}), and at the end the count of errors and of warnings. Gradle 8.9 printed only "see the compiler error
 * output for details", so its builds send no errors.
 *
 * <p>
 * An error keeps the lines Maven's compiler plugin reports for it, without the source line and the caret, which show
 * where it is and change with the line's text. Warnings and notes, an annotation processor's placed in a file and one
 * about a class file in a jar included, are read and left out. Anything else (an error javac placed in no file, a line of no known form, such as javac's own
 * words under a locale other than English) leaves the output unread, and so does a count of errors that differs from
 * the errors read, which shows a line this reader took for something else. Blank lines, which an annotation
 * processor's message can hold, are left out, as Maven's reader leaves them out. The count does not show what javac left
 * out: past {@code -Xmaxerrs} (100 unless the build sets it) javac hands the compiler's listener no further error, and the
 * count Gradle prints is of the errors it was handed; javac's own line naming the total ({@code only showing the first
 * 100 errors, of 105 total}) is not part of the failure, and would leave the output unread if it were. Such a list can still hold a commit only when no module that failed sees its changes
 * ({@link io.codiqo.submit.outcome.CompileFailures#checked}), where the errors it left out are not the commit's either.
 */
@UtilityClass
public class JavaCompileOutput {
    private static final String HEADER = "Compilation failed; see the compiler output below.";
    private static final Pattern ERROR = Pattern.compile("(?<file>.+?):(?<line>\\d+): error: (?<message>.*)");
    /**
     * A warning or note, with the place javac gives it if any: a file and line, or a file alone, as for a class file in a
     * jar ({@code lib.jar(/p/B.class): warning: [classfile] Cannot find annotation method ...}).
     */
    private static final Pattern WARNING = Pattern.compile("(?:.+?: )?warning: .*");
    private static final Pattern NOTE = Pattern.compile("(?:.+?: )?Note: .*");
    private static final Pattern ERROR_COUNT = Pattern.compile("(?<count>\\d+) errors?");
    private static final Pattern WARNING_COUNT = Pattern.compile("\\d+ warnings?");
    private static final Pattern CARET = Pattern.compile("\\s*\\^");
    private static final Pattern INDENTED = Pattern.compile("\\s+\\S.*");

    /** the errors of one compilation by their path relative to the work tree, or none when its output cannot be read in full */
    public Optional<List<CompileErrorModel>> parse(String message, Path root) throws IOException {
        PeekingIterator<String> lines = Iterators.peekingIterator(message.lines().iterator());
        if (lines.hasNext() && HEADER.equals(lines.next())) {
            return read(lines, root);
        }
        return Optional.empty();
    }
    /**
     * A line followed by a caret is the source line of the diagnostic being read: javac prints one under every
     * diagnostic it can place, and code can look like anything, a labelled statement like a warning, or nothing at all, a
     * line of whitespace. Any other blank line is left out, so blank lines are dropped only after the caret is looked
     * for: dropped first, a blank source line would leave its caret to be read as part of the message, or as the source
     * line of the next diagnostic's header.
     */
    private Optional<List<CompileErrorModel>> read(PeekingIterator<String> lines, Path root) throws IOException {
        List<Pair<Matcher, List<String>>> errors = Lists.newArrayList();
        Optional<List<String>> entry = Optional.empty();
        Optional<Integer> counted = Optional.empty();
        while (lines.hasNext()) {
            String line = lines.next();
            boolean caretFollows = lines.hasNext() && CARET.matcher(lines.peek()).matches();
            Matcher error = ERROR.matcher(line);
            Matcher count = ERROR_COUNT.matcher(line);
            if (BooleanUtils.and(new boolean[] { entry.isPresent(), caretFollows })) {
                lines.next();
            } else if (BooleanUtils.and(new boolean[] { entry.isPresent(), INDENTED.matcher(line).matches() })) {
                entry.get().add(line);
            } else if (error.matches()) {
                entry = Optional.of(Lists.newArrayList(error.group("message")));
                errors.add(Pair.of(error, entry.get()));
            } else if (BooleanUtils.or(new boolean[] { WARNING.matcher(line).matches(), NOTE.matcher(line).matches() })) {
                entry = Optional.of(Lists.newArrayList());
            } else if (count.matches()) {
                counted = Optional.ofNullable(Ints.tryParse(count.group("count")));
                entry = Optional.empty();
            } else if (WARNING_COUNT.matcher(line).matches()) {
                entry = Optional.empty();
            } else if (StringUtils.isNotBlank(line)) {
                return Optional.empty();
            }
        }

        if (counted.filter(Integer.valueOf(errors.size())::equals).isPresent()) {
            List<CompileErrorModel> toReturn = Lists.newArrayList();
            for (Pair<Matcher, List<String>> each : errors) {
                Optional<CompileErrorModel> placed = CompileFailures.error(each.getKey().group("file"), each.getKey().group("line"), Optional.empty(), each.getValue(), root);
                if (placed.isEmpty()) {
                    return Optional.empty();
                }
                toReturn.add(placed.get());
            }
            return Optional.of(toReturn).filter(CollectionUtils::isNotEmpty);
        }
        return Optional.empty();
    }
}

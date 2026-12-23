package io.codiqo.llm;

import java.io.StringReader;
import java.util.Deque;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;

import com.google.common.collect.Queues;
import com.google.common.collect.Sets;

/**
 * The credentials a Maven {@code settings.xml} holds: every element named like a secret (a server's {@code password} and
 * {@code passphrase}, a profile's {@code gpg.passphrase}) and the values of a server's {@code httpHeaders}, where a GitLab
 * registry's token is. A comment holds none, so an example password in one masks nothing.
 */
public final class MavenSettingsSecrets extends ImmutableTriple<Set<String>, Set<String>, Set<String>> {
    private static final String USERNAME = "username";
    private static final String HTTP_HEADERS = "httpHeaders";
    private static final String HEADER_VALUE = "value";
    private static final Pattern REFERENCE = Pattern.compile("\\$\\{(?:env\\.)?([^}]+)}");

    private MavenSettingsSecrets(Set<String> values, Set<String> variables, Set<String> usernames) {
        super(values, variables, usernames);
    }
    /** the credentials written in the settings themselves */
    public Set<String> getValues() {
        return getLeft();
    }
    /** the environment variables the settings take a credential from, whose own names may not say that they hold one */
    public Set<String> getVariables() {
        return getMiddle();
    }
    public Set<String> getUsernames() {
        return getRight();
    }
    /**
     * Settings that are no well-formed XML give what stands before the defect. Maven refuses to run with such settings, so
     * they reach a run only beside a Gradle build, which does not read them, and failing here would halt its project.
     */
    public static MavenSettingsSecrets read(String settings) {
        MavenSettingsSecrets toReturn = new MavenSettingsSecrets(Sets.newHashSet(), Sets.newHashSet(), Sets.newHashSet());
        try {
            XMLStreamReader reader = factory().createXMLStreamReader(new StringReader(settings.strip()));
            Deque<String> path = Queues.newArrayDeque();
            StringBuilder text = new StringBuilder();
            while (reader.hasNext()) {
                switch (reader.next()) {
                    case XMLStreamConstants.START_ELEMENT -> {
                        path.push(reader.getLocalName());
                        text.setLength(0);
                    }
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> text.append(reader.getText());
                    case XMLStreamConstants.END_ELEMENT -> {
                        toReturn.add(path.pop(), path, text.toString().strip());
                        text.setLength(0);
                    }
                    default -> {
                        /** a comment, a processing instruction or the end of the document holds no credential */
                    }
                }
            }
            return toReturn;
        } catch (XMLStreamException err) {
            return toReturn;
        }
    }
    private void add(String element, Deque<String> parents, String text) {
        boolean header = BooleanUtils.and(new boolean[] { HEADER_VALUE.equals(element), parents.contains(HTTP_HEADERS) });
        if (USERNAME.equals(element)) {
            getUsernames().add(text);
        } else if (BooleanUtils.or(new boolean[] { header, SecretRedaction.isSecretName(element) })) {
            Set<String> named = Sets.newHashSet();
            REFERENCE.matcher(text).results().map((MatchResult found) -> found.group(1)).forEach(named::add);
            getVariables().addAll(named);
            if (CollectionUtils.isEmpty(named)) {
                getValues().add(text);
                /** the token of a header such as {@code Authorization: Bearer <token>}, which is also used on its own */
                getValues().add(StringUtils.substringAfterLast(text, StringUtils.SPACE));
            }
        }
    }
    private static XMLInputFactory factory() {
        XMLInputFactory toReturn = XMLInputFactory.newFactory();
        toReturn.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        toReturn.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return toReturn;
    }
}

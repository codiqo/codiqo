package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

class SourceTextDeclarationsTest {
    private static final SourceTextDeclarations KOTLIN = kotlin("""
            /* class Buffer in a header */
            package okay
            class Buffer {
              val size = 0
              fun read(): Int {
                val size = 1
                return size
              }
              companion object {
                fun of() = Buffer()
              }
              class Cursor {
                fun read() = "fun read() {"
              }
            }
            interface Source { fun read(): Int }
            fun <T> List<T>.second() = this[1]
            fun `with space`() = 1
            """);
    /** what jdt.ls gives of the same class before its source jar has arrived */
    private static final SourceTextDeclarations DECOMPILED = kotlin("""
            // Source code is decompiled from a .class file using FernFlower decompiler (from Intellij IDEA).
            package okay;

            public final class Buffer {
               private final int size;
               public final int read() {
                  int read = 1;
                  return read(1);
               }
               public final <T> Map<String, T> read(int var1) {
                  return null;
               }
               public static final class Cursor {
                  public int read() {
                     return 0;
                  }
               }
            }
            """);

    @Test
    void aTypeIsNotTakenFromAComment() {
        assertEquals(List.of(2), KOTLIN.find("Buffer").getLines());
        assertEquals(List.of(11), KOTLIN.find("Buffer$Cursor").getLines());
        assertEquals(List.of(15), KOTLIN.find("Source").getLines());
    }
    @Test
    void aMemberIsTheTypesOwnNotAValueInsideAFunctionOrANestedTypes() {
        assertEquals(List.of(3), KOTLIN.find("Buffer", "size", Optional.empty()).getLines());
        assertEquals(List.of(4), KOTLIN.find("Buffer", "read", Optional.empty()).getLines());
        assertEquals(List.of(12), KOTLIN.find("Buffer$Cursor", "read", Optional.empty()).getLines());
    }
    @Test
    void aMemberTheTextLeavesOutIsShownAtItsType() {
        assertEquals(List.of(2), KOTLIN.find("Buffer", "copy", Optional.empty()).getLines());
        assertEquals(List.of(15), KOTLIN.find("Source", "read", Optional.empty()).getLines());
        assertEquals(List.of(8), KOTLIN.find("Buffer$Companion").getLines());
        assertEquals(List.of(9), KOTLIN.find("Buffer$Companion", "of", Optional.empty()).getLines());
    }
    /** shown without a word, the class around a name would pass for its declaration */
    @Test
    void aPlaceThatIsOnlyTheTypeAroundIsNotExact() {
        assertTrue(KOTLIN.find("Buffer").isExact());
        assertTrue(KOTLIN.find("Buffer", "read", Optional.empty()).isExact());
        assertFalse(KOTLIN.find("Buffer", "copy", Optional.empty()).isExact());

        assertEquals(List.of(2), KOTLIN.find("Buffer$Nope").getLines());
        assertFalse(KOTLIN.find("Buffer$Nope").isExact());
        assertEquals(List.of(2), KOTLIN.find("Buffer$Nope", "read", Optional.empty()).getLines(), "the type around has a member of that name, which is another one");
        assertFalse(KOTLIN.find("Buffer$Nope", "read", Optional.empty()).isExact());
    }
    /** braces say what a type holds, whatever the indentation */
    @Test
    void theLayoutOfABodyInBracesDoesNotMatter() {
        SourceTextDeclarations flat = kotlin("""
                package okay
                class Foo {
                fun bar(): Int {
                val baz = 1
                return baz
                }
                fun baz() = 2
                }
                class Row { fun one() = 1
                  fun two() = 2
                }
                """);
        assertEquals(List.of(2), flat.find("Foo", "bar", Optional.empty()).getLines());
        assertEquals(List.of(6), flat.find("Foo", "baz", Optional.empty()).getLines());
        assertEquals(List.of(8), flat.find("Row", "one", Optional.empty()).getLines());
        assertTrue(flat.find("Row", "one", Optional.empty()).isExact());
        assertEquals(List.of(9), flat.find("Row", "two", Optional.empty()).getLines());
    }
    @Test
    void aBodyWithoutBracesIsReadByItsIndentation() {
        SourceTextDeclarations scala = scala("""
                package okay
                class Rate(val size: Int):
                  type Unit

                  def twice =
                    val once = size
                    once * 2
                  def once = size
                object Other:
                  def twice = 0
                """);
        assertEquals(List.of(4), scala.find("Rate", "twice", Optional.empty()).getLines());
        assertEquals(List.of(7), scala.find("Rate", "once", Optional.empty()).getLines());
        assertEquals(List.of(1), scala.find("Rate", "size", Optional.empty()).getLines());
        assertFalse(scala.find("Rate", "size", Optional.empty()).isExact());
    }
    @Test
    void aConstructorAnnotatedOnItsOwnLineIsPartOfTheHeader() {
        SourceTextDeclarations written = kotlin("""
                package okay
                class Repo
                @Inject
                constructor(
                    private val db: Db,
                ) {
                    fun load() = 1
                }
                """);
        assertEquals(List.of(6), written.find("Repo", "load", Optional.empty()).getLines());
    }
    @Test
    void whatACommentOrAStringHoldsIsNoCode() {
        SourceTextDeclarations nested = kotlin("""
                package okay
                /* outer /* inner */ class Hidden */
                class Real {
                  val quote = '"'
                  fun `it's`() = "${if (quote == '"') "{" else "}"} class Hidden"
                  val raw = \"""class Hidden ${ "}" } {"\"""
                  fun bar() = 1
                }
                """);
        assertEquals(List.of(), nested.find("Hidden").getLines());
        assertEquals(List.of(6), nested.find("Real", "bar", Optional.empty()).getLines());
        assertEquals(List.of(4), nested.find("Real", "it's", Optional.empty()).getLines());

        SourceTextDeclarations groovy = groovy("""
                package okay
                '''
                class Hidden
                '''
                /* a /* b */
                class Real {
                  def bar() {}
                  String name(int at) { 'it is {' }
                  int size = 1
                }
                """);
        assertEquals(List.of(), groovy.find("Hidden").getLines());
        assertEquals(List.of(6), groovy.find("Real", "bar", Optional.empty()).getLines());
        assertEquals(List.of(7), groovy.find("Real", "name", Optional.empty()).getLines());
        assertEquals(List.of(8), groovy.find("Real", "size", Optional.empty()).getLines());

        SourceTextDeclarations scala = scala("""
                package okay
                class Real {
                  val open = "${"
                  val told = s"${ Map('a' -> "{") } {"
                  def by = Symbol('b)
                  def bar = '\\''
                  def last = 1
                }
                """);
        assertEquals(List.of(4), scala.find("Real", "by", Optional.empty()).getLines());
        assertEquals(List.of(6), scala.find("Real", "last", Optional.empty()).getLines());
    }
    @Test
    void aKotlinPropertyIsFoundByTheAccessorJavaCalls() {
        assertEquals(List.of(3), KOTLIN.find("Buffer", "getSize", Optional.empty()).getLines());
        assertTrue(KOTLIN.find("Buffer", "getSize", Optional.empty()).isExact());

        SourceTextDeclarations door = kotlin("""
                package okay
                class Door {
                  var isOpen = false
                  fun open() = 1
                  val URL = ""
                  fun getWidth() = 1
                  fun width() = 2
                }
                """);
        assertEquals(List.of(2), door.find("Door", "setOpen", Optional.empty()).getLines());
        assertEquals(List.of(2), door.find("Door", "isOpen", Optional.empty()).getLines());
        assertEquals(List.of(4), door.find("Door", "getURL", Optional.empty()).getLines());
        assertEquals(List.of(5), door.find("Door", "getWidth", Optional.empty()).getLines());
    }
    /** the file declares a function of the asked name too, but that one is compiled under another name */
    @Test
    void aMethodIsFoundWhereTheCompilerPlacedItsCode() {
        SourceTextDeclarations written = kotlin("""
                package okay
                class Answer(
                  @get:JvmName("code") val code: Int,
                ) {
                  @JvmName("-old_code")
                  fun code(): Int = code
                  fun read(at: Int) = 0
                  fun read(
                    at: String,
                  ): Int {
                    val read = at.length
                    return read
                  }
                  @JvmName("told")
                  fun say() {
                    println()
                  }
                  companion object {
                    @JvmStatic fun of() = Answer(1)
                  }
                }
                """);
        assertEquals(List.of(2), written.find("Answer", "code", Optional.of(2)).getLines());
        assertEquals(List.of(5), written.find("Answer", "-old_code", Optional.of(5)).getLines());
        assertEquals(List.of(6), written.find("Answer", "read", Optional.of(6)).getLines());
        assertEquals(List.of(14), written.find("Answer", "told", Optional.of(15)).getLines(), "the declaration, not the first line of its code");
        assertEquals(List.of(14), written.find("Answer", "told", Optional.empty()).getLines());
        assertEquals(List.of(18), written.find("Answer", "of", Optional.of(18)).getLines());
        assertTrue(written.find("Answer", "of", Optional.of(18)).isExact());

        SourceTextDeclarations.Found generated = written.find("Answer", "copy", Optional.of(1));
        assertEquals(List.of(1), generated.getLines());
        assertFalse(generated.isExact());

        assertEquals(List.of(6), written.find("Answer", "read", Optional.of(16)).getLines().stream().limit(1).toList(), "a line of another file of that name");
        assertFalse(written.find("Answer", "gone", Optional.of(16)).isExact());

        SourceTextDeclarations renamed = kotlin("""
                @file:JvmName("Links")
                package okay
                class Link {
                  /** once {@code JvmName("gone")} */
                  @JvmName("uri") @Deprecated(message = "get()") fun toUri(): Uri {
                    val uri = text
                    return parse(uri)
                  }
                  val text: String
                    @JvmName("plain") get() {
                      return ""
                    }
                }
                """);
        assertEquals(List.of(4), renamed.find("Link", "uri", Optional.of(5)).getLines());
        assertEquals(List.of(8), renamed.find("Link", "plain", Optional.of(10)).getLines());
        assertFalse(renamed.find("Link", "gone", Optional.empty()).isExact());
        assertFalse(renamed.find("Link", "Links", Optional.empty()).isExact());

        SourceTextDeclarations local = kotlin("""
                package okay
                class Media {
                  fun charset(): Int {
                    val charset = 3
                    return charset
                  }
                  val size: Int
                    get() {
                      val size = 3
                      return size
                    }
                }
                """);
        assertEquals(List.of(2), local.find("Media", "charset", Optional.of(3)).getLines());
        assertEquals(List.of(6), local.find("Media", "getSize", Optional.of(8)).getLines());

        SourceTextDeclarations below = scala("""
                package okay
                case class A(n: Int) {
                  override def toString = "a"
                }
                case class B(n: Int)
                """);
        assertEquals(List.of(4), below.find("B", "toString", Optional.of(4)).getLines(), "not the one of the class above");
        assertFalse(below.find("B", "toString", Optional.of(4)).isExact());

        SourceTextDeclarations inherited = scala("""
                package okay
                class Bag {
                  def iterator: Iterator[Int] = new Iterator[Int] {
                    def next() = 1
                  }
                }
                """);
        assertFalse(inherited.find("Bag$$anon$1", "drop", Optional.of(2)).isExact(), "a method the anonymous class inherits");
        assertEquals(List.of(5), DECOMPILED.find("Buffer$Cursor", "read", Optional.of(200)).getLines().stream().map(line -> line - 8).toList(), "the compiler's lines are not the decompiled text's");
    }
    @Test
    void theTypeAFunctionExtendsIsNotItsName() {
        SourceTextDeclarations written = kotlin("""
                package okay
                fun Scope.plus(other: Int): Scope = this
                fun <T> Scope<T>.minus(other: Int) = this
                fun Scope(at: Int): Scope = Fixed(at)
                class C(val size: Int, p: P) {
                  val total by p.size
                }
                """);
        assertEquals(List.of(3), written.find("ScopeKt", "Scope", Optional.empty()).getLines());
        assertEquals(List.of(2), written.find("ScopeKt", "minus", Optional.empty()).getLines());
        assertEquals(List.of(4), written.find("C", "size", Optional.empty()).getLines());
        assertFalse(written.find("C", "size", Optional.empty()).isExact());
    }
    @Test
    void aCompleteBlockHidesNoMemberAfterIt() {
        SourceTextDeclarations written = scala("""
                package okay
                class M {
                 private def x = {
                    1
                    }
                    def load(
                  a: Int
                ): Int = {
                    1
                  }
                  def go = 1
                  def sum(
                    a: Int
                  ): Int =
                    val go = a
                    go
                }
                """);
        assertEquals(List.of(10), written.find("M", "go", Optional.empty()).getLines());
        assertEquals(List.of(5), written.find("M", "load", Optional.empty()).getLines());
    }
    @Test
    void aBraceInTheHeaderIsNotTheBody() {
        SourceTextDeclarations written = kotlin("""
                package okay
                class Box : Lid by object : Lid { fun go() = 0 } {
                  private class Holder(val size: Int)
                  private constructor(n: Int) {
                    val size = n
                  }
                  fun go() = 1
                }
                """);
        assertEquals(List.of(6), written.find("Box", "go", Optional.empty()).getLines());
        assertEquals(List.of(2), written.find("Box$Holder", "size", Optional.empty()).getLines());
        assertFalse(written.find("Box$Holder", "size", Optional.empty()).isExact());
    }
    @Test
    void aPackageObjectIsFoundByTheNameOfItsClass() {
        SourceTextDeclarations written = scala("""
                package scala
                package object math {
                  val told = s"$${"
                  def max(x: Int, y: Int): Int = x
                }
                """);
        assertEquals(List.of(1), written.find("package$").getLines());
        assertEquals(List.of(3), written.find("package$", "max", Optional.empty()).getLines());
    }
    @Test
    void aFilesFunctionsBelongToTheClassTheCompilerMakesForThem() {
        assertEquals(List.of(16), KOTLIN.find("BufferKt", "second", Optional.empty()).getLines());
        assertEquals(List.of(17), KOTLIN.find("BufferKt", "with space", Optional.empty()).getLines());
        assertEquals(List.of(), KOTLIN.find("BufferKt", "size", Optional.empty()).getLines());
        assertEquals(List.of(), KOTLIN.find("BufferKt").getLines());
    }
    /** the value named like the parameter is a function's own, and no type is declared between the two */
    @Test
    void aTypeWithoutABodyHasNoneOfTheCodeAfterIt() {
        SourceTextDeclarations scala = scala("""
                package okay
                object Rates {
                  case class Rate(name: String)
                  def load(): Rate = {
                    val name = "x"
                    Rate(name)
                  }
                }
                """);
        assertEquals(List.of(2), scala.find("Rates$Rate", "name", Optional.empty()).getLines());
        assertEquals(List.of(3), scala.find("Rates", "load", Optional.empty()).getLines());

        SourceTextDeclarations kotlin = kotlin("""
                package okay
                data class Config(val name: String)
                fun load(): Config {
                  val name = "x"
                  return Config(name)
                }
                """);
        assertEquals(List.of(1), kotlin.find("Config", "name", Optional.empty()).getLines());
        assertEquals(List.of(2), kotlin.find("ConfigKt", "load", Optional.empty()).getLines());
    }
    /** the companion object, the initializer and the operator come first, so the first declarations written are not the type's own */
    @Test
    void aFunctionsOwnValueIsNoMemberWhateverTheBodyStartsWith() {
        SourceTextDeclarations cache = kotlin("""
                package okay
                class Cache(private val size: Int) {
                    companion object {
                        const val TAG = "c"
                    }
                    init {
                        val most = size
                    }
                    val total = 0
                    fun trim() {
                        val size = 1
                        val total = 1
                    }
                }
                """);
        assertEquals(List.of(1), cache.find("Cache", "size", Optional.empty()).getLines());
        assertEquals(List.of(8), cache.find("Cache", "total", Optional.empty()).getLines());
        assertEquals(List.of(9), cache.find("Cache", "trim", Optional.empty()).getLines());

        SourceTextDeclarations vec = scala("""
                package okay
                class Vec(val at: Int)
                  extends Base(
                    at) {
                  def +(that: Vec): Vec = {
                    val sum = at + that.at
                    new Vec(sum)
                  }
                  def sum: Int = at
                }
                """);
        assertEquals(List.of(8), vec.find("Vec", "sum", Optional.empty()).getLines());

        SourceTextDeclarations couple = scala("""
                package okay
                case class Couple[A,
                                  B]
                  (var one: A, var two: B)
                  extends Product2[A, B]
                {
                  def swap(): Unit = ()
                }
                """);
        assertEquals(List.of(6), couple.find("Couple", "swap", Optional.empty()).getLines());

        SourceTextDeclarations zipped = scala("""
                package okay
                private[okay] class Zipped
                  [A: ClassTag, B: ClassTag](
                    var one: A)
                  extends Base[A](one) {
                  def clear(): Unit = ()
                }
                """);
        assertEquals(List.of(5), zipped.find("Zipped", "clear", Optional.empty()).getLines());
        assertEquals(List.of(1), vec.find("Vec", "at", Optional.empty()).getLines());
    }
    /** the member less indented than the others encloses none of those after it */
    @Test
    void aMemberOutOfLineHidesNoneAfterIt() {
        SourceTextDeclarations written = scala("""
                package okay
                class Pool {
                  def open(): Unit = ()
                 private def drain(): Unit = {
                    val left = 1
                 }
                  def left: Int = 0
                }
                """);
        assertEquals(List.of(3), written.find("Pool", "drain", Optional.empty()).getLines());
        assertEquals(List.of(6), written.find("Pool", "left", Optional.empty()).getLines());
    }
    /** a header can close, extend a type and open its body on lines no deeper than the type's own */
    @Test
    void aHeaderOfSeveralLinesBelongsToItsType() {
        SourceTextDeclarations written = kotlin("""
                package okay
                class Pool(
                    size: Int,
                    names: List[String]
                )
                extends Base(size)
                with Closeable
                {
                  def close(): Unit = ()
                 private def drain(): Unit = {
                 }
                }
                class Lane(
                  val at: Int,
                ) : Base(), Closeable {
                  fun open() = at
                }
                fun close() = Unit
                """);
        assertEquals(List.of(8), written.find("Pool", "close", Optional.empty()).getLines());
        assertEquals(List.of(9), written.find("Pool", "drain", Optional.empty()).getLines());
        assertEquals(List.of(15), written.find("Lane", "open", Optional.empty()).getLines());
        assertEquals(List.of(12), written.find("Lane", "close", Optional.empty()).getLines());
    }
    @Test
    void aCallInsideAGenericFunctionIsNoDeclaration() {
        SourceTextDeclarations written = kotlin("""
                package okay
                class Db {
                  fun <T> query(sql: String): T = execute { conn -> run(conn, sql) }
                  fun <K : Comparable<K>, V> Map<K, V>.run(sql: String): Int = 0
                }
                """);
        assertEquals(List.of(3), written.find("Db", "run", Optional.empty()).getLines());
        assertEquals(List.of(2), written.find("Db", "query", Optional.empty()).getLines());
    }
    @Test
    void aClassDecompiledToJavaIsReadAsJava() {
        assertEquals(List.of(3), DECOMPILED.find("Buffer").getLines());
        assertEquals(List.of(5, 9), DECOMPILED.find("Buffer", "read", Optional.empty()).getLines());
        assertEquals(List.of(4), DECOMPILED.find("Buffer", "size", Optional.empty()).getLines());
        assertEquals(List.of(13), DECOMPILED.find("Buffer$Cursor", "read", Optional.empty()).getLines());
    }
    private static SourceTextDeclarations kotlin(String text) {
        return new SourceTextDeclarations("Any.kt", text.lines().toList());
    }
    private static SourceTextDeclarations scala(String text) {
        return new SourceTextDeclarations("Any.scala", text.lines().toList());
    }
    private static SourceTextDeclarations groovy(String text) {
        return new SourceTextDeclarations("Any.groovy", text.lines().toList());
    }
}

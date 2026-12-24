package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

class WrittenDeclarationsTest {
    private static final WrittenDeclarations KOTLIN = written("""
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
    private static final WrittenDeclarations DECOMPILED = written("""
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
        assertEquals(List.of(2), KOTLIN.linesOf("Buffer"));
        assertEquals(List.of(11), KOTLIN.linesOf("Buffer$Cursor"));
        assertEquals(List.of(15), KOTLIN.linesOf("Source"));
    }
    @Test
    void aMemberIsTheTypesOwnNotAValueInsideAFunctionOrANestedTypes() {
        assertEquals(List.of(3), KOTLIN.linesOf("Buffer", "size"));
        assertEquals(List.of(4), KOTLIN.linesOf("Buffer", "read"));
        assertEquals(List.of(12), KOTLIN.linesOf("Buffer$Cursor", "read"));
    }
    @Test
    void aMemberTheTextLeavesOutIsShownAtItsType() {
        assertEquals(List.of(2), KOTLIN.linesOf("Buffer", "getSize"));
        assertEquals(List.of(15), KOTLIN.linesOf("Source", "read"));
        assertEquals(List.of(2), KOTLIN.linesOf("Buffer$Companion"));
    }
    @Test
    void aFilesFunctionsBelongToTheClassTheCompilerMakesForThem() {
        assertEquals(List.of(16), KOTLIN.linesOf("BufferKt", "second"));
        assertEquals(List.of(17), KOTLIN.linesOf("BufferKt", "with space"));
        assertEquals(List.of(), KOTLIN.linesOf("BufferKt", "size"));
        assertEquals(List.of(), KOTLIN.linesOf("BufferKt"));
    }
    /** the value named like the parameter is a function's own, and no type is declared between the two */
    @Test
    void aTypeWithoutABodyHasNoneOfTheCodeAfterIt() {
        WrittenDeclarations scala = written("""
                package okay
                object Rates {
                  case class Rate(name: String)
                  def load(): Rate = {
                    val name = "x"
                    Rate(name)
                  }
                }
                """);
        assertEquals(List.of(2), scala.linesOf("Rates$Rate", "name"));
        assertEquals(List.of(3), scala.linesOf("Rates", "load"));

        WrittenDeclarations kotlin = written("""
                package okay
                data class Config(val name: String)
                fun load(): Config {
                  val name = "x"
                  return Config(name)
                }
                """);
        assertEquals(List.of(1), kotlin.linesOf("Config", "name"));
        assertEquals(List.of(2), kotlin.linesOf("ConfigKt", "load"));
    }
    /** the companion object, the initializer and the operator come first, so the first declarations written are not the type's own */
    @Test
    void aFunctionsOwnValueIsNoMemberWhateverTheBodyStartsWith() {
        WrittenDeclarations cache = written("""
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
        assertEquals(List.of(1), cache.linesOf("Cache", "size"));
        assertEquals(List.of(8), cache.linesOf("Cache", "total"));
        assertEquals(List.of(9), cache.linesOf("Cache", "trim"));

        WrittenDeclarations vec = written("""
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
        assertEquals(List.of(8), vec.linesOf("Vec", "sum"));

        WrittenDeclarations couple = written("""
                package okay
                case class Couple[A,
                                  B]
                  (var one: A, var two: B)
                  extends Product2[A, B]
                {
                  def swap(): Unit = ()
                }
                """);
        assertEquals(List.of(6), couple.linesOf("Couple", "swap"));
        assertEquals(List.of(1), vec.linesOf("Vec", "at"));
    }
    /** the member less indented than the others encloses none of those after it */
    @Test
    void aMemberOutOfLineHidesNoneAfterIt() {
        WrittenDeclarations written = written("""
                package okay
                class Pool {
                  def open(): Unit = ()
                 private def drain(): Unit = {
                    val left = 1
                 }
                  def left: Int = 0
                }
                """);
        assertEquals(List.of(3), written.linesOf("Pool", "drain"));
        assertEquals(List.of(6), written.linesOf("Pool", "left"));
    }
    /** a header can close, extend a type and open its body on lines no deeper than the type's own */
    @Test
    void aHeaderOfSeveralLinesBelongsToItsType() {
        WrittenDeclarations written = written("""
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
        assertEquals(List.of(8), written.linesOf("Pool", "close"));
        assertEquals(List.of(9), written.linesOf("Pool", "drain"));
        assertEquals(List.of(15), written.linesOf("Lane", "open"));
        assertEquals(List.of(12), written.linesOf("Lane", "close"));
    }
    @Test
    void aCallInsideAGenericFunctionIsNoDeclaration() {
        WrittenDeclarations written = written("""
                package okay
                class Db {
                  fun <T> query(sql: String): T = execute { conn -> run(conn, sql) }
                  fun <K : Comparable<K>, V> Map<K, V>.run(sql: String): Int = 0
                }
                """);
        assertEquals(List.of(3), written.linesOf("Db", "run"));
        assertEquals(List.of(2), written.linesOf("Db", "query"));
    }
    @Test
    void aClassDecompiledToJavaIsReadAsJava() {
        assertEquals(List.of(2), DECOMPILED.linesOf("Buffer"));
        assertEquals(List.of(4, 8), DECOMPILED.linesOf("Buffer", "read"));
        assertEquals(List.of(3), DECOMPILED.linesOf("Buffer", "size"));
        assertEquals(List.of(12), DECOMPILED.linesOf("Buffer$Cursor", "read"));
    }
    private static WrittenDeclarations written(String text) {
        return new WrittenDeclarations(text.lines().toList());
    }
}

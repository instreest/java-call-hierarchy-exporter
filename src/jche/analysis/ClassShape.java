// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Set;

/**
 * クラスファイルの<b>形の指紋</b>（メソッドの本体を除いた中身のハッシュ）。依存 jar のクラスが「本体だけ変わった」のか
 * 「JDT から見える形が変わった」のかを見分けるために使う（{@link LibraryDiff} の「クラスごとに比べる」）。
 *
 * <h2>何を入れて何を外すか</h2>
 * JDT は依存 jar のクラスから、型の頭・フィールド・メソッドの宣言・アノテーション・定数の値などを読み、メソッドの本体
 * （{@code Code} 属性）は読まない。そこで、クラスファイルのうち次のものだけを外し、残りをすべて指紋に入れる。
 * <ul>
 *   <li>メソッドの {@code Code} 属性（命令列・例外表と、その中の行番号・ローカル変数・スタックマップの属性）</li>
 *   <li>{@code BootstrapMethods} 属性（{@code invokedynamic} と動的な定数の引数。指すのは命令列だけ）</li>
 *   <li>定数プールのうち、上の 2 つからしか指されない項目</li>
 * </ul>
 * 何が外から見えるか（可視性・合成メンバーかどうか）は選ばない。private なメンバーも、コンパイラが作ったメンバー
 * （ラムダの本体の {@code lambda$m$0}・{@code $assertionsDisabled}）も入れる。本体にラムダを足すと形が変わったことに
 * なるが、多すぎても解析し直すファイルが増えるだけで、少なすぎると取りこぼす。
 *
 * <h2>定数プールの番号に依らせない</h2>
 * 宣言が指す定数（名前・記述子・定数の値）は定数プールの番号で書いてあり、本体を変えると番号がずれる。番号のままハッシュに
 * 入れると本体だけの変更でも指紋が変わるので、番号は<b>指している中身</b>に置き換えてから入れる。そのために、属性ごとの
 * 並び（どこが定数プールの番号か）を知っている必要がある。JVMS 4.7 の属性のうち宣言に付くものは読み、<b>知らない属性
 * （Scala・AspectJ などが足す独自の属性）とモジュールの属性のあるクラス、読み進められなかったクラスは、指紋を作らない</b>
 * （空文字を返す。呼び出し側はそのクラスを大きさと CRC で比べる＝本体だけの変更でも「変わった」になる）。
 */
final class ClassShape {

    /** 指紋の桁数（{@link jche.util.FileHash} と同じ、SHA-256 の先頭 16 桁） */
    private static final int HEX_LENGTH = 16;
    private static final int MAGIC = 0xCAFEBABE;
    /** 定数プールの入れ子を辿る深さの上限（正しいクラスファイルは 3 段まで。輪になった壊れたファイルで止まらないため） */
    private static final int MAX_DEPTH = 8;

    /** 指紋に入れない属性（メソッドの本体と、命令列からしか指されないもの） */
    private static final Set<String> SKIPPED = Set.of("Code", "BootstrapMethods");

    private final byte[] bytes;
    private final DataInputStream in;
    private final DataOutputStream out;
    private int[] tags;
    /** 定数プールの各項目の、{@link #bytes} の中での位置（タグの次のバイト） */
    private int[] offsets;

    private ClassShape(byte[] bytes, OutputStream sink) {
        this.bytes = bytes;
        this.in = new DataInputStream(new ByteArrayInputStream(bytes));
        this.out = new DataOutputStream(sink);
    }

    /**
     * クラスファイルの形の指紋。作れなければ空文字（クラスファイルでない・知らない属性がある・読み進められない）
     */
    static String of(byte[] classFile) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            new ClassShape(classFile, new DigestOutputStream(OutputStream.nullOutputStream(), digest)).read();
            StringBuilder sb = new StringBuilder(HEX_LENGTH);
            byte[] hash = digest.digest();
            for (int i = 0; i < HEX_LENGTH / 2; i++) {
                sb.append(Character.forDigit((hash[i] >> 4) & 0xF, 16)).append(Character.forDigit(hash[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (IOException | RuntimeException | NoSuchAlgorithmException e) {
            return "";
        }
    }

    /** 読み進められない・形の指紋を作れない（{@link #of} が空文字を返す） */
    private static IOException unreadable(String what) {
        return new IOException(what);
    }

    private void read() throws IOException {
        if (in.readInt() != MAGIC) {
            throw unreadable("magic");
        }
        out.writeInt(in.readInt());   // minor・major（クラスファイルの版で JDT の読み方が変わりうる）
        readConstantPool();
        out.writeShort(in.readUnsignedShort());   // access_flags
        constant(in.readUnsignedShort(), 0);      // this_class
        constant(in.readUnsignedShort(), 0);      // super_class（Object は 0）
        int interfaces = count();
        for (int i = 0; i < interfaces; i++) {
            constant(in.readUnsignedShort(), 0);
        }
        for (int kind = 0; kind < 2; kind++) {    // フィールド、メソッド
            int members = count();
            for (int i = 0; i < members; i++) {
                out.writeShort(in.readUnsignedShort());   // access_flags
                constant(in.readUnsignedShort(), 0);      // name
                constant(in.readUnsignedShort(), 0);      // descriptor
                attributes();
            }
        }
        attributes();
        if (in.available() != 0) {
            throw unreadable("trailing bytes");
        }
    }

    /** 個数（u2）を読み、指紋にも入れる（並びの区切りが分かるように） */
    private int count() throws IOException {
        int n = in.readUnsignedShort();
        out.writeShort(n);
        return n;
    }

    private void readConstantPool() throws IOException {
        int count = in.readUnsignedShort();
        tags = new int[count];
        offsets = new int[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            tags[i] = tag;
            offsets[i] = bytes.length - in.available();
            switch (tag) {
                case 1 -> in.skipNBytes(in.readUnsignedShort());            // Utf8
                case 3, 4 -> in.skipNBytes(4);                              // Integer・Float
                case 5, 6 -> {                                              // Long・Double（2 つ分の番号を使う）
                    in.skipNBytes(8);
                    i++;
                }
                case 7, 8, 16, 19, 20 -> in.skipNBytes(2);                  // Class・String・MethodType・Module・Package
                case 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);             // 参照・NameAndType・Dynamic・InvokeDynamic
                case 15 -> in.skipNBytes(3);                                // MethodHandle
                default -> throw unreadable("constant tag " + tag);
            }
        }
    }

    private int u2At(int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }

    /**
     * 定数プールの番号を、指している中身にして指紋に入れる。0（無い。{@code Object} の親・無名クラスの名前など）は
     * 0 という印を入れる。ほかの項目を指す項目は、指す先の中身まで辿る
     */
    private void constant(int index, int depth) throws IOException {
        if (index == 0) {
            out.writeByte(0);
            return;
        }
        if (index >= tags.length || tags[index] == 0 || depth > MAX_DEPTH) {
            throw unreadable("constant index " + index);
        }
        int tag = tags[index];
        int at = offsets[index];
        out.writeByte(tag);
        switch (tag) {
            case 1 -> {
                int length = u2At(at);
                out.writeShort(length);
                out.write(bytes, at + 2, length);
            }
            case 3, 4 -> out.write(bytes, at, 4);
            case 5, 6 -> out.write(bytes, at, 8);
            case 7, 8, 16, 19, 20 -> constant(u2At(at), depth + 1);
            case 9, 10, 11, 12 -> {
                constant(u2At(at), depth + 1);
                constant(u2At(at + 2), depth + 1);
            }
            case 15 -> {
                out.writeByte(bytes[at]);
                constant(u2At(at + 1), depth + 1);
            }
            // 動的な定数・invokedynamic は BootstrapMethods の番号を持つ。宣言の側からは指されない
            default -> throw unreadable("constant tag " + tag + " in a declaration");
        }
    }

    /** 属性の並び（個数と各属性）。{@link #SKIPPED} の属性は読み飛ばし、名前も指紋に入れない */
    private void attributes() throws IOException {
        int n = in.readUnsignedShort();
        for (int i = 0; i < n; i++) {
            int nameIndex = in.readUnsignedShort();
            String name = utf8(nameIndex);
            long length = in.readInt() & 0xFFFFFFFFL;
            if (length > in.available()) {
                throw unreadable("attribute length");
            }
            if (SKIPPED.contains(name)) {
                in.skipNBytes(length);
                continue;
            }
            int end = in.available() - (int) length;
            constant(nameIndex, 0);
            attribute(name, (int) length);
            if (in.available() != end) {
                throw unreadable("attribute " + name);
            }
        }
        out.writeByte(0xFF);   // 並びの終わり
    }

    private String utf8(int index) throws IOException {
        if (index <= 0 || index >= tags.length || tags[index] != 1) {
            throw unreadable("utf8 index " + index);
        }
        int at = offsets[index];
        // 属性の名前は ASCII。そうでない名前は知らない属性として扱われる
        return new String(bytes, at + 2, u2At(at), java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** 属性 1 つの中身。定数プールの番号は中身に置き換える。知らない属性は読めないものとして扱う */
    private void attribute(String name, int length) throws IOException {
        switch (name) {
            case "ConstantValue", "Signature", "SourceFile", "NestHost" -> constant(in.readUnsignedShort(), 0);
            case "Synthetic", "Deprecated" -> {
                // 中身は無い
            }
            case "SourceDebugExtension" -> {
                byte[] raw = in.readNBytes(length);
                out.writeInt(raw.length);
                out.write(raw);
            }
            case "Exceptions", "NestMembers", "PermittedSubclasses" -> {
                int n = count();
                for (int i = 0; i < n; i++) {
                    constant(in.readUnsignedShort(), 0);
                }
            }
            case "InnerClasses" -> {
                int n = count();
                for (int i = 0; i < n; i++) {
                    constant(in.readUnsignedShort(), 0);      // 入れ子の型
                    constant(in.readUnsignedShort(), 0);      // 外側の型（無名・ローカルは 0）
                    constant(in.readUnsignedShort(), 0);      // 単純名（無名は 0）
                    out.writeShort(in.readUnsignedShort());   // 修飾子
                }
            }
            case "EnclosingMethod" -> {
                constant(in.readUnsignedShort(), 0);
                constant(in.readUnsignedShort(), 0);
            }
            case "MethodParameters" -> {
                int n = in.readUnsignedByte();
                out.writeByte(n);
                for (int i = 0; i < n; i++) {
                    constant(in.readUnsignedShort(), 0);
                    out.writeShort(in.readUnsignedShort());
                }
            }
            case "AnnotationDefault" -> elementValue(0);
            case "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations" -> annotations();
            case "RuntimeVisibleParameterAnnotations", "RuntimeInvisibleParameterAnnotations" -> {
                int n = in.readUnsignedByte();
                out.writeByte(n);
                for (int i = 0; i < n; i++) {
                    annotations();
                }
            }
            case "RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations" -> {
                int n = count();
                for (int i = 0; i < n; i++) {
                    typeAnnotationTarget();
                    annotation(0);
                }
            }
            case "Record" -> {
                int n = count();
                for (int i = 0; i < n; i++) {
                    constant(in.readUnsignedShort(), 0);   // 成分の名前
                    constant(in.readUnsignedShort(), 0);   // 記述子
                    attributes();
                }
            }
            default -> throw unreadable("unknown attribute " + name);
        }
    }

    private void annotations() throws IOException {
        int n = count();
        for (int i = 0; i < n; i++) {
            annotation(0);
        }
    }

    private void annotation(int depth) throws IOException {
        constant(in.readUnsignedShort(), 0);   // アノテーションの型
        int pairs = count();
        for (int i = 0; i < pairs; i++) {
            constant(in.readUnsignedShort(), 0);   // 要素の名前
            elementValue(depth);
        }
    }

    private void elementValue(int depth) throws IOException {
        if (depth > 64) {
            throw unreadable("annotation nesting");
        }
        int tag = in.readUnsignedByte();
        out.writeByte(tag);
        switch (tag) {
            case 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' -> constant(in.readUnsignedShort(), 0);
            case 'e' -> {
                constant(in.readUnsignedShort(), 0);
                constant(in.readUnsignedShort(), 0);
            }
            case '@' -> annotation(depth + 1);
            case '[' -> {
                int n = count();
                for (int i = 0; i < n; i++) {
                    elementValue(depth + 1);
                }
            }
            default -> throw unreadable("element value tag " + tag);
        }
    }

    /**
     * 型アノテーションの付く場所（target_type・target_info・type_path。JVMS 4.7.20）。定数プールの番号は無いので、
     * そのまま指紋に入れる。命令列の中の場所（0x40 以上）は Code 属性の中にしか無い
     */
    private void typeAnnotationTarget() throws IOException {
        int type = in.readUnsignedByte();
        out.writeByte(type);
        int size = switch (type) {
            case 0x00, 0x01, 0x16 -> 1;
            case 0x10, 0x17 -> 2;
            case 0x11, 0x12 -> 2;
            case 0x13, 0x14, 0x15 -> 0;
            default -> throw unreadable("type annotation target " + type);
        };
        out.write(in.readNBytes(size));
        int path = in.readUnsignedByte();
        out.writeByte(path);
        out.write(in.readNBytes(path * 2));
    }
}

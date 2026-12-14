// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.cache;

/**
 * F 行（ブロックの先頭。{@code F パス サイズ エラー数 ハッシュ 構文エラー数 未解決数 crc}）。
 *
 * <p>以前は列の配列（{@code String[]}）のまま持ち回り、読む側が {@code f[1]}・{@code f.length >= 2}・
 * {@code columnAt(f, 4)} と添字で読んでいた。列の位置と「無い・壊れた列をどう読むか」をここ 1 か所に置く。
 * 壊れた F 行（列が足りない・数でない）は例外にせず、どの今のソースとも一致しない値にする
 * （そのブロックは使われず、ファイルは解析し直される）。
 *
 * @param path         ソースファイルの相対パス。列が無ければ null
 * @param size         ファイルのサイズ。列が無い・数でなければ {@link #NO_SIZE}（どのファイルのサイズとも一致しない）
 * @param errors       コンパイルエラーの総数（構文エラーを含む）。0 でなければ、そのファイルは「ビルドが通らない」状態で
 *                     解析されている（warnings.txt に載せる）。列が無い・数でなければ 0
 * @param hash         内容ハッシュ。空なら、どの中身とも一致しない（解析のあいだに中身が変わった・解析に失敗した印のブロック）
 * @param syntaxErrors 構文エラーの数。列が無い・数でなければ 0
 * @param unresolved   使える候補の無い U 行の数（{@link UnresolvedCallFact#hasUsableCandidate}）。ブロックを書き写すときに
 *                     U 行を読まずに数えるため。列が無い・数でなければ 0
 * @param crc          ブロックの検査値（{@link BlockChecksum#hex}）。無ければ空文字（どの計算結果とも一致しない）
 */
public record FileRow(String path, long size, int errors, String hash, int syntaxErrors, int unresolved,
                      String crc) {

    /** サイズの列が無い・数でない */
    public static final long NO_SIZE = -1;

    /** F 行の列（{@link CacheFormat#columnsOf}。先頭は行種別）から */
    public static FileRow fromRow(String[] cols) {
        return new FileRow((cols.length >= 2) ? cols[1] : null, sizeOf(cols), intColumn(cols, 3),
                CacheFormat.columnAt(cols, 4), intColumn(cols, 5), intColumn(cols, 6), CacheFormat.columnAt(cols, 7));
    }

    /** ファイルに書く 1 行 */
    public String toRow() {
        return CacheFormat.joinRow(String.valueOf(CacheFormat.ROW_FILE), path, String.valueOf(size),
                String.valueOf(errors), hash, String.valueOf(syntaxErrors), String.valueOf(unresolved), crc);
    }

    public FileRow withHash(String newHash) {
        return new FileRow(path, size, errors, newHash, syntaxErrors, unresolved, crc);
    }

    public FileRow withCrc(String newCrc) {
        return new FileRow(path, size, errors, hash, syntaxErrors, unresolved, newCrc);
    }

    /**
     * ブロックの検査値を求めて、crc の列に入れたもの。F 行（crc 列を空にした形）と {@code body} の各行から求める
     * （{@link CacheFormat} の「ブロックの検査値」。F 行の件数も守る）
     *
     * @param body F 行の次からブロックの終わりまでの行
     */
    public FileRow sealedWith(Iterable<String> body) {
        BlockChecksum checksum = new BlockChecksum();
        checksum.addWithoutLastColumn(withCrc("").toRow());
        for (String line : body) {
            checksum.add(line);
        }
        return withCrc(checksum.hex());
    }

    private static long sizeOf(String[] cols) {
        if (cols.length < 3) {
            return NO_SIZE;
        }
        try {
            return Long.parseLong(cols[2]);
        } catch (NumberFormatException e) {
            return NO_SIZE;
        }
    }

    private static int intColumn(String[] row, int index) {
        if (row.length <= index) {
            return 0;
        }
        try {
            return Integer.parseInt(row[index].trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}

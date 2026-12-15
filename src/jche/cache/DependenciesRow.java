// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.cache;

/**
 * I 行（{@code I 依存する型 自分の宣言の指紋}）。必ず F 行の直後に 1 行ある
 * （差分更新が、ブロックを読み進める前に依存を判定するため）。
 *
 * @param deps         依存する型（完全修飾名とオンデマンド import の {@code p.*}。カンマ区切り）。無ければ空文字
 * @param declarations 自分の宣言の指紋（宣言の鍵と修飾子と定数の値のハッシュ）。無ければ空文字
 */
public record DependenciesRow(String deps, String declarations) {

    /** 依存も宣言も無い（解析に失敗したファイルの印のブロック） */
    public static final DependenciesRow EMPTY = new DependenciesRow("", "");

    /** I 行の列（{@link CacheFormat#columnsOf}。先頭は行種別）から。列が無ければ空文字 */
    public static DependenciesRow fromRow(String[] cols) {
        return new DependenciesRow(CacheFormat.columnAt(cols, 1), CacheFormat.columnAt(cols, 2));
    }

    /** ファイルに書く 1 行 */
    public String toRow() {
        return CacheFormat.joinRow(String.valueOf(CacheFormat.ROW_DEPENDENCIES), deps, declarations);
    }
}

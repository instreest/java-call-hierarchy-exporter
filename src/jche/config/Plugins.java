// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.config;

import java.util.ArrayList;
import java.util.List;

import jche.extension.RuleProvider;
import jche.extension.TypeCandidateProvider;
import jche.util.Log;
import jche.util.Messages;

/**
 * 設定に書かれたFQNから拡張クラスを読み込む。
 *
 * <p>探す場所はこのツール自身のクラスパスだけ（同梱の {@code jche.builtin.*}）。利用者のフォルダから
 * {@code .java} をコンパイルして読む・{@code .class} や {@code .jar} を読む仕組み（{@code plugin.folders}）は
 * 廃止した。フォルダに紛れ込んだ思ってもみないコードが、解析を動かす環境（ビルド環境）で動いてしまうからである。
 * 具象クラスの決め方は設定ファイル（ライブラリ呼び出し規則・対応表）で書く（経緯は docs/plugin-folders-removal-qa.md）。
 */
public final class Plugins {

    private Plugins() {
    }

    /**
     * 設定に書かれた拡張を読み込んで {@code init} まで済ませる。
     *
     * 探す場所は、このツール自身のクラスパス（{@code jche.builtin.*} の同梱拡張）だけ。
     */
    public static <T> List<T> load(Config config, List<String> classNames, Class<T> type) {
        ClassLoader loader = Plugins.class.getClassLoader();
        List<T> out = new ArrayList<>();
        for (String className : classNames) {
            try {
                Object o = Class.forName(className, true, loader)
                        .getDeclaredConstructor().newInstance();
                T plugin = type.cast(o);
                init(plugin, config);
                out.add(plugin);
                Log.info(Messages.format("config.plugin.loaded", className, type.getSimpleName()));
            } catch (Exception e) {
                // 拡張の読み込み失敗は致命的ではないが、黙って無視すると
                // 「設定したのに効いていない」ことに気づけないため必ず出力する
                Log.warn(Messages.format("config.plugin.loadFailed", className, e));
            }
        }
        return out;
    }

    /**
     * 拡張に設定を渡す。どのインターフェースも同じ形の {@code init(Properties, Path)} を
     * 持つが、共通の親を作ると拡張ポイントが1つに見えてしまうため、ここで振り分ける。
     */
    private static void init(Object plugin, Config config) {
        try {
            if (plugin instanceof TypeCandidateProvider provider) {
                provider.init(config.raw, config.configDir);
            } else if (plugin instanceof RuleProvider rules) {
                rules.init(config.raw, config.configDir);
            }
        } catch (RuntimeException e) {
            // 初期化に失敗した拡張は「設定が効いていない状態」で動くので、必ず知らせる
            Log.warn(Messages.format("config.plugin.initFailed", plugin.getClass().getName(), e));
        }
    }
}

// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 一括パースの立て直し（{@link BatchRecovery}）の検査。JDT の代わりに、止まり方を決めた偽の解析を渡す。
 *
 * <p>立て直しを誤ると、ファイルが黙って消える（どのバッチにも入らず、失敗とも数えられない）か、事実がバッチの
 * 組み方に依るようになる。守っていたのは {@code test/incremental} の「バッチの組み方」の節だけで、JDT が実際に止まる
 * 題材（依存 jar に無いクラス・数千段の式）を解析する必要があり、止まる位置や数を変えた形を足しにくかった。
 * ここでは止まり方を 4 つの型にして（下の {@link Fake}）、段の選び方・積むバッチ・終わることを見る。
 * JDT がその題材で本当にそう止まるか、添えたら直るかは見ない（それは {@code test/incremental}）。
 *
 * <p>ファイルは文字列。{@code "P.java@1"} と {@code "P.java@2"} は同じ名前の組（{@code @} より前がコンパイル単位の名前）。
 */
public final class BatchRecoveryCheck {

    private static int failures;
    private static int checked;

    private BatchRecoveryCheck() {
    }

    /** 偽の解析。JDT の止まり方を 4 つの型で真似る */
    private static final class Fake implements BatchRecovery.Engine<String> {
        /** 本体の解決で溢れるファイル。手前までは受け取れ、そこで StackOverflowError */
        final Set<String> deep = new HashSet<>();
        /** 準備の段（全ファイルの型の束縛）で溢れるファイル。バッチにいるだけで、1 つも受け取れずに StackOverflowError */
        final Set<String> prep = new HashSet<>();
        /**
         * 例外なしに打ち切られるファイル -> 同じ解析にいれば打ち切られなくなるファイル（null なら何を添えても打ち切られる）。
         * 手前までは受け取れ、そこで例外なしに止まる
         */
        final Map<String, String> aborts = new HashMap<>();
        /** 添えるファイルが JDT を止めている（外すまで、どのバッチも 1 つも受け取れずに例外） */
        boolean brokenContext;

        final List<String> stopContext = new ArrayList<>();
        final List<List<String>> parsed = new ArrayList<>();
        final List<String> delivered = new ArrayList<>();
        final List<String> alone = new ArrayList<>();
        int probes;
        int drops;

        @Override
        public BatchRecovery.Attempt<String> parse(List<String> todo) {
            parsed.add(List.copyOf(todo));
            if (parsed.size() > 10_000) {
                throw new IllegalStateException("終わらない");
            }
            if (brokenContext) {
                return new BatchRecovery.Attempt<>(List.of(), todo, new IllegalStateException("context"));
            }
            for (String f : todo) {
                if (prep.contains(f)) {
                    return new BatchRecovery.Attempt<>(List.of(), todo, new StackOverflowError());
                }
            }
            List<String> finished = new ArrayList<>();
            for (int i = 0; i < todo.size(); i++) {
                String f = todo.get(i);
                if (deep.contains(f)) {
                    return new BatchRecovery.Attempt<>(finished, todo.subList(i, todo.size()),
                            new StackOverflowError());
                }
                if (abortsIn(f, todo)) {
                    return new BatchRecovery.Attempt<>(finished, todo.subList(i, todo.size()), null);
                }
                finished.add(f);
            }
            delivered.addAll(todo);
            return new BatchRecovery.Attempt<>(finished, List.of(), null);
        }

        private boolean abortsIn(String f, List<String> todo) {
            if (!aborts.containsKey(f)) {
                return false;
            }
            String cure = aborts.get(f);
            return cure == null || !(todo.contains(cure) || stopContext.contains(cure));
        }

        @Override
        public String unitNameOf(String file) {
            int at = file.indexOf('@');
            return (at < 0) ? file : file.substring(0, at);
        }

        @Override
        public String nameOf(String file) {
            return file;
        }

        @Override
        public boolean addRelated(List<String> unit, List<String> todo) {
            boolean added = false;
            for (String f : unit) {
                String r = aborts.get(f);
                if (r != null && !unit.contains(r) && !stopContext.contains(r)) {
                    stopContext.add(r);
                    added |= !todo.contains(r);
                }
            }
            return added;
        }

        @Override
        public boolean stopsAlone(List<String> unit) {
            probes++;
            if (brokenContext) {
                return true;
            }
            for (String f : unit) {
                if (deep.contains(f) || prep.contains(f) || abortsIn(f, unit)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean dropBrokenContext(List<String> unit) {
            if (!brokenContext) {
                return false;
            }
            brokenContext = false;
            drops++;
            return true;
        }

        @Override
        public void alone(String file) {
            alone.add(file);
        }

        Fake run(List<String> files) throws IOException {
            new BatchRecovery<>(this).run(files);
            return this;
        }
    }

    public static void main(String[] args) throws IOException {
        List<String> ten = files(10);

        // ---- 止まらなければ 1 回で終わる ----
        Fake calm = new Fake().run(ten);
        expect("止まらない: 解析は 1 回", 1, calm.parsed.size());
        expect("止まらない: 全部受け取る", ten, calm.delivered);
        expect("止まらない: 脇に置かない", List.of(), calm.alone);

        // ---- 途中のファイルの本体で溢れる: そのファイルを脇に置き、前と後ろを別のバッチにする ----
        Fake middle = new Fake();
        middle.deep.add("F4.java");
        middle.run(ten);
        expect("途中で溢れる: 積むバッチ", List.of(ten, ten.subList(0, 4), ten.subList(5, 10)), middle.parsed);
        expect("途中で溢れる: 脇に置くのは止まったファイル", List.of("F4.java"), middle.alone);
        expect("途中で溢れる: 最初の組だけの試しはしない（どこで止まったか分かっている）", 0, middle.probes);
        expect("途中で溢れる: 残りは元の並びで受け取る", without(ten, "F4.java"), middle.delivered);

        // ---- 最初のファイルで溢れる: 1 つも受け取っていないので、最初の組だけで試してから脇に置く ----
        Fake first = new Fake();
        first.deep.add("F0.java");
        first.run(ten);
        expect("最初で溢れる: 最初の組だけで 1 回試す", 1, first.probes);
        expect("最初で溢れる: 半分に分けず、残りは 1 つのバッチ", List.of(ten, ten.subList(1, 10)), first.parsed);
        expect("最初で溢れる: 脇に置く", List.of("F0.java"), first.alone);

        // ---- 準備の段で溢れる（後ろのファイルが原因）: 最初の組は止まらないので、半分ずつに分けて行き着く ----
        List<String> eight = files(8);
        Fake late = new Fake();
        late.prep.add("F7.java");
        late.run(eight);
        expect("後ろが原因: 半分に分けたバッチ", List.of(eight, eight.subList(0, 4), eight.subList(4, 8),
                eight.subList(4, 6), eight.subList(6, 8), eight.subList(6, 7), eight.subList(7, 8)), late.parsed);
        expect("後ろが原因: 脇に置くのは原因のファイルだけ", List.of("F7.java"), late.alone);
        expect("後ろが原因: 原因でないファイルは全部受け取る", eight.subList(0, 7), late.delivered);

        // ---- 例外なしの打ち切り: 関わるファイルを添えれば直る。受け取った分と残りを別のバッチで解析し直す ----
        Fake cured = new Fake();
        cured.aborts.put("F2.java", "Other.java");
        cured.aborts.put("F6.java", "Other.java");   // 同じ原因で止まるファイルがもう 1 つ
        cured.run(ten);
        expect("打ち切り（添えれば直る）: 積むバッチ", List.of(ten, ten.subList(0, 2), ten.subList(2, 10)), cured.parsed);
        expect("打ち切り（添えれば直る）: 添えたものは残りにも添えるので、止まるのは 1 回", List.of("Other.java"),
                cured.stopContext);
        expect("打ち切り（添えれば直る）: 脇に置かない", List.of(), cured.alone);
        expect("打ち切り（添えれば直る）: 全部受け取る", ten, cured.delivered);
        // 添えても直らなければ脇に置く
        Fake stubborn = new Fake();
        stubborn.aborts.put("F2.java", null);
        stubborn.run(ten);
        expect("打ち切り（直らない）: 脇に置く", List.of("F2.java"), stubborn.alone);
        expect("打ち切り（直らない）: 残りは受け取る", without(ten, "F2.java"), stubborn.delivered);
        // 関わるファイルがもうバッチにいる（渡していないものが増えない）なら、添えて解析し直さない
        Fake inBatch = new Fake();
        inBatch.aborts.put("F2.java", null);
        inBatch.aborts.put("F3.java", "F9.java");
        inBatch.run(ten);
        expect("関わるファイルがバッチにいる: 止まるのは直らないファイルの 1 回だけ",
                List.of(ten, ten.subList(0, 2), ten.subList(3, 10)), inBatch.parsed);

        // ---- 添えるファイルが止めている: 外したら同じバッチをそのまま解析し直す ----
        Fake context = new Fake();
        context.brokenContext = true;
        context.run(ten);
        expect("添えるファイルが原因: 同じバッチを解析し直す", List.of(ten, ten), context.parsed);
        expect("添えるファイルが原因: 外すのは 1 回", 1, context.drops);
        expect("添えるファイルが原因: 脇に置かない", List.of(), context.alone);

        // ---- 同じ名前の組は、前後に分けない ----
        List<String> paired = List.of("P.java@1", "A.java", "P.java@2", "B.java");
        Fake pairHalves = new Fake();
        pairHalves.prep.add("B.java");
        pairHalves.run(paired);
        expect("半分に分けても組は同じバッチ", true,
                pairHalves.parsed.contains(List.of("P.java@1", "P.java@2")));
        expect("半分に分けても組は同じバッチ: 脇に置くのは原因だけ", List.of("B.java"), pairHalves.alone);
        // 組の片方を受け取ったあとで、もう片方で止まる: 受け取った片方は「前」に入れず、止まった片方だけを脇に置く
        List<String> split = List.of("A.java", "P.java@1", "Q.java", "P.java@2", "R.java");
        Fake pairStop = new Fake();
        pairStop.deep.add("P.java@2");
        pairStop.run(split);
        expect("組の途中で止まる: 積むバッチ",
                List.of(split, List.of("A.java", "Q.java"), List.of("P.java@1", "R.java")), pairStop.parsed);
        expect("組の途中で止まる: 脇に置く", List.of("P.java@2"), pairStop.alone);
        // 組の最初で止まる: 組のどちらも脇に置く（1 つずつ解析する）
        Fake pairFirst = new Fake();
        pairFirst.deep.add("P.java@1");
        pairFirst.run(split);
        expect("組の最初で止まる: 組をどちらも脇に置く", List.of("P.java@1", "P.java@2"), pairFirst.alone);
        expect("組の最初で止まる: 残りは受け取る", List.of("A.java", "Q.java", "R.java"), pairFirst.delivered);

        // ---- halves: 組の数で半分。組が 1 つなら分けない ----
        expect("halves: 組が 1 つ", List.of(List.of("P.java@1", "P.java@2")),
                BatchRecovery.halves(List.of("P.java@1", "P.java@2"), new Fake()::unitNameOf));
        expect("halves: 奇数は後ろが多い", List.of(List.of("F0.java"), List.of("F1.java", "F2.java")),
                BatchRecovery.halves(files(3), new Fake()::unitNameOf));

        // ---- どんな止まり方でも: 終わる・どのファイルも「受け取る」か「脇に置く」のちょうど一方に 1 回・並びは元のまま ----
        Random random = new Random(20261214);
        for (int round = 0; round < 300; round++) {
            int n = 1 + random.nextInt(40);
            List<String> all = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (random.nextInt(8) == 0 && i + 1 < n) {
                    all.add("F" + i + ".java@1");
                    all.add("F" + i + ".java@2");
                    i++;
                } else {
                    all.add("F" + i + ".java");
                }
            }
            Fake fake = new Fake();
            fake.brokenContext = random.nextInt(6) == 0;
            for (String f : all) {
                switch (random.nextInt(12)) {
                    case 0 -> fake.deep.add(f);
                    case 1 -> fake.prep.add(f);
                    case 2 -> fake.aborts.put(f, null);
                    case 3 -> fake.aborts.put(f, "Other.java");
                    case 4 -> fake.aborts.put(f, all.get(random.nextInt(all.size())));
                    default -> { }
                }
            }
            String what = "無作為 " + round + "（" + n + " 件）";
            fake.run(all);
            List<String> seen = new ArrayList<>(fake.delivered);
            seen.addAll(fake.alone);
            expect(what + ": どのファイルもちょうど 1 回", sorted(all), sorted(seen));
            Set<String> hard = new HashSet<>(fake.deep);
            hard.addAll(fake.prep);
            fake.aborts.forEach((f, cure) -> {
                if (cure == null) {
                    hard.add(f);
                }
            });
            expect(what + ": 必ず止まるファイルは受け取らない", true, fake.alone.containsAll(hard));
            // 組は一緒に脇に置くので、組の名前で比べる
            Set<String> mayStop = new HashSet<>();
            for (String f : hard) {
                mayStop.add(fake.unitNameOf(f));
            }
            for (String f : fake.aborts.keySet()) {
                mayStop.add(fake.unitNameOf(f));
            }
            boolean onlyStopping = true;
            for (String f : fake.alone) {
                onlyStopping &= mayStop.contains(fake.unitNameOf(f));
            }
            expect(what + ": 脇に置くのは止まりうるファイル（とその組の相手）だけ", true, onlyStopping);
            boolean ordered = true;
            for (List<String> batch : fake.parsed) {
                int last = -1;
                for (String f : batch) {
                    int at = all.indexOf(f);
                    ordered &= at > last;
                    last = at;
                }
            }
            expect(what + ": バッチの中は元の並び", true, ordered);
            // 解析の回数は件数に比例する程度（止まるたびにバッチ全体を何十回も解析し直さない）
            expect(what + ": 解析の回数 " + fake.parsed.size() + " が 4 × 件数 + 4 以下", true,
                    fake.parsed.size() <= 4 * all.size() + 4);
        }

        if (failures == 0) {
            System.out.println("  OK   一括パースの立て直し（BatchRecovery）: " + checked + " 件");
        } else {
            System.out.println("  NG   一括パースの立て直し（BatchRecovery）: " + failures + " / " + checked
                    + " 件が期待と違います");
            System.exit(1);
        }
    }

    private static List<String> files(int n) {
        List<String> files = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            files.add("F" + i + ".java");
        }
        return files;
    }

    private static List<String> without(List<String> files, String file) {
        List<String> rest = new ArrayList<>(files);
        rest.remove(file);
        return rest;
    }

    private static List<String> sorted(List<String> files) {
        List<String> copy = new ArrayList<>(files);
        java.util.Collections.sort(copy);
        return copy;
    }

    private static void expect(String what, Object expected, Object actual) {
        checked++;
        if (!java.util.Objects.equals(expected, actual)) {
            failures++;
            System.out.println("  NG   " + what + " = " + actual + "（期待: " + expected + "）");
        }
    }
}

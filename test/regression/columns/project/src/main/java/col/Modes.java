package col;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;

/** 呼び出し命令（invocation-mode）とディスクリプタ（descriptor）の題材 */
public class Modes implements Comparable<Modes> {

    interface Shape {
        double area();

        default String describe() {
            return name() + area();
        }

        private String name() {
            return "shape";
        }

        static Shape unit() {
            return () -> 1.0;
        }
    }

    static class Square implements Shape, AutoCloseable {
        @Override
        public double area() {
            return 4.0;
        }

        @Override
        public String toString() {
            return "square";
        }

        @Override
        public void close() {
        }

        /** 共変の戻り値（宣言は Object clone()、実装は Square） */
        Square copy() {
            return this;
        }
    }

    private int secret(int[] values, String... names) {
        return values.length + names.length;
    }

    static long twice(long v) {
        return v * 2;
    }

    private static void hidden() {
    }

    static class Kit {
        static void util() {
        }
    }

    static class SubKit extends Kit {
    }

    @Override
    public int compareTo(Modes o) {
        return 0;
    }

    public void all(Shape shape, Square square, List<Square> squares, Comparable<Modes> cmp) throws Exception {
        secret(new int[0], "a");            // private のインスタンスメソッド
        twice(1L);                          // static
        hidden();                           // private static
        SubKit.util();                      // 親の static を子クラス名で（修飾する型は SubKit）
        shape.area();                       // インターフェースの abstract
        shape.describe();                   // インターフェースの default（中で private を呼ぶ）
        Shape.unit();                       // インターフェースの static
        square.area();                      // クラス経由
        shape.toString();                   // インターフェースの変数で Object のメソッド
        square.toString();
        cmp.compareTo(this);                // 総称型の消去（ブリッジ経由）
        compareTo(this);
        for (Square s : squares) {          // 拡張 for の iterator()
            s.copy();
        }
        try (Square s = new Square()) {     // try-with-resources の close()
            s.area();
        }
        Supplier<String> ref = square::toString;   // メソッド参照
        ref.get();
        Comparator<Modes> c = Modes::compareTo;
        c.compare(this, this);
        List<String> list = new ArrayList<>();
        list.add("x");                      // jar の型
        super.hashCode();                   // super
    }

    /** クラスファイルのメソッド参照が、呼び出し先の宣言のままにならない形 */
    public Object special(int[] ints, String[][] names, java.lang.invoke.MethodHandle mh) throws Throwable {
        ints.clone();                       // 配列の clone は配列の型で参照する（[I.clone ()Ljava/lang/Object;）
        names.clone();
        mh.invokeExact(1, "a");             // シグネチャ多相: 呼び出し箇所の型（式文は void）
        String s = (String) mh.invoke(names);   // キャストの型が戻り値
        return mh.invoke();                 // ほかは Object
    }
}

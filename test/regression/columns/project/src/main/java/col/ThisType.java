package col;

/** 実行時クラスの持ち回り（this への呼び出しを、new された型から 1 件に決める） */
public class ThisType {

    /** new した型が分かる。Base#run の中の step() は A#step だけ */
    public void direct() {
        new A().run();
    }

    /** 子が run() を上書きして super.run() する。Base#run の中の step() は B#step だけ */
    public void viaSuper() {
        Base b = new B();
        b.run();
    }

    /** 引数で渡す。呼び出し元ごとに決まる */
    public void viaParam() {
        go(new A());
        go(new B());
    }

    private void go(Base b) {
        b.run();
    }

    /** 匿名クラス。Base#run の中の step() は匿名クラスの step だけ */
    public void anonymous() {
        Base b = new Base() {
            @Override
            protected void step() {
            }
        };
        b.run();
    }

    /** 型が分からない（引数のまま）。候補を全部出す */
    public void unknown(Base b) {
        b.run();
    }

    /** 本体付きの enum 定数。Mode#label の中の text() は定数ごとの本体 */
    public void enumBody() {
        Mode.ON.label();
    }

    enum Mode {
        ON {
            @Override
            String text() {
                return "on";
            }
        },
        OFF {
            @Override
            String text() {
                return "off";
            }
        };

        Mode() {
            text();
        }

        abstract String text();

        String label() {
            return text();
        }
    }
}

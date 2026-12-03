package col;

/** テンプレートメソッドの親。step() / init() は子が上書きする */
public abstract class Base {

    protected Base() {
        init();
    }

    protected void init() {
    }

    public void run() {
        step();
        this.step();
        Runnable later = () -> step();
        later.run();
        new Helper().help();
        other().step();
        log();
    }

    protected abstract void step();

    /** 別のオブジェクトを返す（this ではないので、その先は絞れない） */
    protected Base other() {
        return this;
    }

    private void log() {
    }

    /** 内部クラスから外側のメソッドを呼ぶ（レシーバは外側のオブジェクト。内部クラスの this ではない） */
    class Helper {
        void help() {
            step();
        }
    }
}

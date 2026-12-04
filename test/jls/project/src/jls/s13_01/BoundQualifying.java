package jls.s13_01;

// §13.1・§4.6: 型変数・交差型の受け手を修飾する型。消去は左端の境界（BqBase）だが、呼び出し先がその型の
// メンバでないとき、javac は受け手を呼び出し先を宣言した型へキャストして呼ぶ（checkcast BqRole; invokeinterface BqRole.act）。
// JlsCheck が C 行の qualifier と命令を javac と突き合わせる
class BqBase {
    void work() {
    }
}

interface BqRole {
    void act();
}

interface BqSubRole extends BqRole {
}

class BqImpl extends BqBase implements BqSubRole {
    public void act() {
    }
}

class BoundQualifying {
    <X extends BqBase & BqRole> void leftBound(X x) {
        x.work();               // 左端の境界 BqBase のメンバ: invokevirtual BqBase.work
    }

    <X extends BqBase & BqRole> void otherBound(X x) {
        x.act();                // BqBase のメンバでない: invokeinterface BqRole.act
    }

    <X extends BqBase & BqSubRole> void inheritedByOtherBound(X x) {
        x.act();                // 境界 BqSubRole ではなく、宣言した BqRole
    }

    <X extends BqImpl> void classBound(X x) {
        x.act();                // 境界 BqImpl のメンバ: invokevirtual BqImpl.act
    }

    void cast(Object o) {
        ((BqBase & BqRole) o).act();
    }
}

package jls.s13_01;

import static jls.s13_01.StSub.imported;

// §13.1: static メソッドの呼び出しを修飾する型。javac は invokestatic の所有型に、型名で書いたならその型、
// 式で書いたなら式の型、単純名なら（そのメソッドをメンバに持つ）最も内側の囲む型を書く。
// 宣言した型（StBase）とは限らない。JlsCheck が C 行の qualifier を javac の所有型と突き合わせる
class StBase {
    static void util() {
    }

    static void imported() {
    }
}

class StSub extends StBase {
}

class StLeaf extends StSub {
    void bySimpleName() {
        util();                 // 修飾する型は囲む型 StLeaf
    }

    class Inner {
        void fromInner() {
            util();             // 最も内側の「メンバに持つ」囲む型は StLeaf（javac は宣言した StBase を書く）
        }
    }
}

class StaticQualifying {
    void byTypeName() {
        StSub.util();           // 修飾する型は StSub
    }

    void byDeclaringType() {
        StBase.util();          // 宣言した型と同じ
    }

    void byExpression(StLeaf leaf) {
        leaf.util();            // 式の型 StLeaf
    }

    void byStaticImport() {
        imported();             // インポート宣言に書いた型 StSub
    }
}

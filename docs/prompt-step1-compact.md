# TASK
Build a CLI tool: config file in; `call-hierarchy.csv`, `methods.csv`, `run.log` out = all call paths of a Java project. Backticked output text is a contract: copy exactly. Never ask; decide and report.
R0 (TOP PRIORITY, beats every other rule) The tool always ends. No input may make it loop forever, recurse without bound, or walk for hours without output. Section 0 lists every guard: implement ALL of them, and pass the section 10 test.
R1 Never drop a call silently: unresolved / not narrowed / cut off => row, note or WARN.
R2 Unsure => keep more candidates.
R3 Same input => same bytes: no threads, no HashMap/HashSet iteration; keep recorded order of edges and candidates; sort ONLY where stated (String.compareTo).

# 0 TERMINATION (R0)
Two layers. Layer 1 makes every loop finite. Layer 2 (cutoffs) is the safety net: it bounds the work even when the input is huge or a layer 1 guard has a bug. Keep both; never drop a guard because "it cannot happen".
Layer 1, loop guards:
- G1 call cycle (8.3): before descending into a target test onPath = the reals of path[0..d] AND the hidden stack. On the path => write its row with the CYCLE note, do NOT descend. The check is per path; a global visited set is NOT a substitute (it drops calls, R1).
- G2 pass (8.3) does not increase d, so depth never stops it; only onPath with hidden (and C4) do. Cases: `Ex.ping -> Ex.pong -> Ex.ping` with Ex excluded; a lambda that calls its own enclosing method. Never call pass for a target that is onPath.
- G3 type graph (5.1, 5.6, 5.7, 6): every loop over supertypes or subtypes, on JDT bindings or on facts (walk, superclassChain, the supertype loops of 5.6/5.7, transitiveSubtypes, classChain, superinterfaces, isSubtypeOf) keeps a seen-set and handles each type once. Never assume the hierarchy is acyclic.
- G4 reachable (7) and any other graph search: worklist + visited set, no recursion.
- G5 AST parent loops (5.5) stop at a null parent. No retry loops, no waiting, no stdin, no threads.
- G6 any Throwable (StackOverflowError too) ends the run with `[ERROR]`, exit 1 (section 1). Never catch and continue inside a loop.
Layer 2, cutoffs. Each leaves a trace (R1); the exit code stays 0; unresolved rows, methods.csv and run.log are still written:
- C1 depth: d >= maxDepth => do not descend. Trace: DEPTH note on the rows at depth maxDepth (8.4).
- C2 rows: rows >= max.rows => stop the WHOLE walk, remaining roots too. Trace: W1 (8.6).
- C3 silent: silent >= max.rows => stop the WHOLE walk. silent = frames passed without writing a row (constructor frames, pass calls) since the last written row. Without it a row-less subtree (constructors calling constructors, excluded code) grows exponentially and C2 never fires. Trace: W2.
- C4 nesting: d + nesting >= 512 in pass => do not follow. Trace: W3.
- C5 candidates: n > expand.max.candidates => rows for the first min(n,20) targets only, no descent below them. Trace: `UNEXPANDED:CHA` rows + note (8.4), W4, W5.
- C6 jar supertypes: depth 32 in walk (5.1); superclassChain holds at most 32 names. No trace.
C2 and C3 are off when max.rows <= 0. maxDepth is never unlimited (3).

# 1 BUILD
Java 25; JDT is the only dependency. `src/jche/CallHierarchyExporter.java` (package jche; 1 arg = config path) starts with:
```
//DEPS org.eclipse.jdt:org.eclipse.jdt.core:3.46.0
//JAVA 25
//SOURCES *.java **/*.java
```
Only package jche.analysis imports org.eclipse.jdt; it turns files into facts (records of String/int/enum).
Exit 0 on success, WARNs included. Config/IO error, exception, arg count != 1 => `[ERROR] <msg>` on stderr, exit 1.

# 2 NAMES
- typeFqn(t): e = t.getErasure(); e.getQualifiedName() (`p.Outer.Inner`); if empty (anonymous/local): e.getBinaryName() (`p.Outer$1`).
- pkg = t.getPackage().getName() or "".
- key(m): ALWAYS d = m.getMethodDeclaration(); `<typeFqn(d.getDeclaringClass())>#<name>(<p1>,<p2>)`, no spaces; name `<init>` for constructors; param = typeFqn of the erased type; array `X[]`; primitive as is; type variable = erasure of its bound or java.lang.Object; varargs = array. `void save(T t,int n)` in shop.Repo<T> => `shop.Repo#save(java.lang.Object,int)`.
- sig = key after `#`. simpleType = typeFqn minus `pkg.`.
- label = simpleType + `.` + shown; shown = method name; for a constructor the part of simpleType after its last `.` (`Main.Main`, `Outer.Inner.Inner`).
- frame(m,line) = `at <pkg>.<simpleType with . as $>.<real name>(<File.java>:<line>)`; real name keeps `<init>`/`<clinit>`; file = m's source file, no folder; no `<pkg>.` if pkg empty. For a lambda node: its type + real name of its enclosing method (5.5).

# 3 CONFIG
UTF-8 (skip BOM); NOT java.util.Properties. Each line: trim; skip if empty or starts with `#`/`!`; split at first `=`, trim both; `\` is a plain char; last duplicate wins; empty value = absent; unknown key ignored. No `=` => error with line number. Lists: split `,`, trim, drop empties.
Keys (default):
- project.root (required): relative to the config file's folder.
- source.folders (src/main/java if present, else src): list under project.root; list order = folder number.
- library.folders (lib if present): list; the `*.jar` directly inside, by name, are the classpath.
- entry.packages (empty = whole mode): root patterns.
- exclude.packages (empty): patterns of callees that get no row.
- source.encoding (UTF-8). max.depth (50; <=0 => 512). max.rows (5000000; <=0 => unlimited). expand.max.candidates (3).
- output.folder (.): relative to the config file's folder.
- output.encoding (UTF-8-BOM): `UTF-8-BOM` = UTF-8 after the bytes EF BB BF; else a Java charset name.
Errors: project.root missing; non-integer; unknown charset. Missing listed folder: WARN, skip.
Patterns (on pkg, typeFqn, name): `p.*` pkg==p | `p.**` pkg==p or starts with `p.` | `p.Type` typeFqn equal | `p.Type#name` typeFqn and name equal. `*` elsewhere => error.

# 4 JDT
Files: per source folder in config order, every `*.java` below it, sorted by relative path (`/`). Parse them:
```java
Map<String,String> o = JavaCore.getOptions();
JavaCore.setComplianceOptions(JavaCore.latestSupportedJavaVersion(), o);
ASTParser p = ASTParser.newParser(AST.getJLSLatest());
p.setCompilerOptions(o);
p.setResolveBindings(true);
p.setBindingsRecovery(true);
p.setEnvironment(jarPaths, srcFolders, srcFolderEncodings, true);
p.createASTs(files, fileEncodings, new String[0], new FileASTRequestor() {
  public void acceptAST(String path, CompilationUnit cu) { /* store */ }
}, null);
```
- acceptAST only stores. When received count == passed count, still inside that acceptAST, extract the facts of the whole batch in file order.
- Compile-error file: some cu.getProblems() isError(). Analyze it anyway; null bindings => 5.8.
- "Type declaration" = TypeDeclaration, EnumDeclaration, RecordDeclaration, AnnotationTypeDeclaration, AnonymousClassDeclaration: handle all five. Line = cu.getLineNumber(pos).

# 5 FACTS (ASTVisitor; record in visit(), pre-order)
## 5.1 Type fact per type declaration
kind `I` if isInterface(), else `A` if abstract, else `C`.
```
walk(t, via, depth):  # walk(T, null, 0) fills T.supertypes, T.jarPairs; one seen-set per T
  for p in [t.superclass] + t.interfaces:
    n = typeFqn(p)
    if n == null or n == "java.lang.Object": continue
    if via: jarPairs += via + ">" + n
    if n in seen: continue
    seen += n
    if !via or p.isFromSource(): supertypes += n
    if !p.isFromSource() and !p.isRecovered() and depth < 32: walk(p, n, depth+1)
```
superclassChain: superclass names upward; add a source type then stop; stop before java.lang.Object; at most 32 names (C6).
## 5.2 Declarations (seq = running number per file)
- MethodDeclaration: key, line of its name, hasBody = getBody()!=null, mods = binding.getModifiers() limited to public protected private static final abstract default. Null binding: no declaration; caller inside is UNKNOWN.
- Implicit constructor: on entering a non-interface type whose body has no constructor, declare each isConstructor() of typeBinding.getDeclaredMethods() (none => `<typeFqn>#<init>()`); type line; hasBody. Always, used or not.
- Type line: line of the type name; anonymous: start line of the AnonymousClassDeclaration.
- `<typeFqn>#<clinit>()` (type line, static, hasBody): declare once, at the first of these met in the type: static FieldDeclaration (with or without initializer; interface fields are static), static Initializer, EnumConstantDeclaration. Other types: none.
## 5.3 Caller (stack)
- inside a method/constructor: it. Inside a lambda body: its lambda node.
- instance field initializer / instance init block: EVERY constructor of the type without a `this(...)` call among its top-level statements (one starting with `super(...)` counts; the implicit one if none written); one edge per such constructor.
- static field initializer / static init block / enum constant: the type's `<clinit>`.
- leaving a nested type restores the outer caller. Otherwise UNKNOWN.
## 5.4 Edges: construct => callee binding; line
- MethodInvocation => resolveMethodBinding(); line of the name. Sets qualType, recv.
- SuperMethodInvocation => same; mods += `super`; recv THIS.
- ClassInstanceCreation, ConstructorInvocation, SuperConstructorInvocation (even to Object), EnumConstantDeclaration => resolveConstructorBinding(); start line.
- ExpressionMethodReference, TypeMethodReference, SuperMethodReference, CreationReference => resolveMethodBinding(); start line; an ordinary edge from the current caller, plus 5.7. `Type::m` recv TYPE; `super::m` mods += `super`, recv THIS; `X[]::new` has no binding: record nothing.
- LambdaExpression => 5.5. Implicit `super()` => below.
Recorded at visit, parent first: `a.b().c()` gives c then b; `f(g())` f then g; `new T().m()` m then T's constructor. Never sort by line.
Implicit `super()`: (1) constructor with a body and no explicit `this(...)`/`super(...)`: record on visiting it, line of its name; (2) implicit constructor: when declared, type line. Not if the superclass is null, java.lang.Object, Enum or Record. Callee: the no-arg constructor in superclass.getDeclaredMethods(); anonymous class: each superclass constructor with as many params as the anonymous class's own constructor. recv TYPE; none => nothing.
calleeMods = mods of callee.getMethodDeclaration() (+ `finalclass` if its declaring class is final) (+ `super`).
qualType: `expr.m()`/`expr::m` erased static type of expr; `Type::m` Type; bare `m()` innermost enclosing type that is subtype of/equal to the callee's class; `super.m()` superclass of the innermost enclosing type. EMPTY if callee is constructor/static/private, or callee's class is java.lang.Object, or equals the callee's class.
recv by the receiver's AST node kind (no receiver expression, e.g. `new`: TYPE) => note text:
- none or unqualified `this` => THIS `own class (this)`
- MethodInvocation => RETURN `return value (factory method etc.)`
- FieldAccess, or Name bound to a field => FIELD `field`
- Name bound to a type => TYPE `type name (unbound method reference)`
- Name bound to a parameter => PARAM `parameter (passed in from outside the method)`
- ClassInstanceCreation, or Name bound to a local variable => LOCAL `local variable`
- other (cast, parentheses, `super.f`, `super.m()`, array access, unresolved) => OTHER `receiver unknown`
## 5.5 Lambda node (if caller known and fm = resolveTypeBinding().getFunctionalInterfaceMethod() has a key)
```
enclosing(lambda): st = false; for n in ancestors, nearest first:
  MethodDeclaration => return it
  Initializer => st = isStatic;  EnumConstantDeclaration => st = true;  FieldDeclaration => st = isStatic
  type declaration (anonymous too) => return its <clinit> if st else its <init>  # stop at the first type
```
Declare a method: type = enclosing method's type; name `lambda$<n>` (n unique in the type); params of key(fm); line = lambda start; private; hasBody; isLambda. Record a creation edge caller -> node (lambda start line, mods private, recv TYPE). Body calls: caller = node. If not possible: no node, no edge, body calls go to the outer caller.
## 5.6 Override fact
For each source method M (not constructor/static/private) and each method S of every transitive supertype with the same name and param count where M.overrides(S) (JDT): if sig(S) != sig(M) record M => key(S). (9: UserRepo.save => `demo.Repo#save(java.lang.Object)`.)
## 5.7 FN set: key(fm) of every lambda and method reference (fm = its functional method), plus key(x) of each method x in its interface's superinterfaces with fm.isSubsignature(x).
## 5.8 Unresolved (not edges)
- 5.4 construct with null binding: (caller, line, name, BINDING_FAILED), once per caller; name = method name, or `<init>`.
- UNKNOWN caller: (none, line, name, CALLER_UNRESOLVED) for each 5.4 construct except lambdas.

# 6 GRAPH
Method table, unique by key, first wins, files in parse order: all declarations (hasSource) + each undeclared edge callee as external (hasSource=false, hasBody=TRUE, mods = calleeMods).
Lists sorted ascending, no duplicates: subs[P] += T for P in T.supertypes, += child for each jarPair `child>parent`; supers[T] = T.supertypes; jarSupers[child] += parent. Source type = has a type fact.
```
transitiveSubtypes(T): out=[]; seen={}; stack=[T]
  while stack not empty:
    cur = stack.pop()  # LIFO
    for s in subs[cur] not yet in seen:
      seen += s; stack.push(s)  # push jar types too
      if s is a source type: out += s
classChain(T): T + its superclassChain; if that ends in a source type, continue with its chain; stop at a type already in the result (G3)
superinterfaces(T): BFS (seen-set) over supers[] only, from the classes of classChain(T), nearest first, minus classChain members
isSubtypeOf(T,A): T == A or A reachable via supers/jarSupers (search with a seen-set)
mostSpecific(L): L without types that have a proper subtype in L; if nothing is left: L
```

# 7 resolve(edge) -> (targets, label). First match on callee name / calleeMods:
- name `<init>` => [callee], STATIC_BOUND:CTOR
- `super` => [implOf(qualType, or callee's type if empty) or callee], STATIC_BOUND:SUPER
- private => [callee], STATIC_BOUND:PRIVATE;  static => STATIC_BOUND:STATIC
- final => NOT_OVERRIDABLE:FINAL_METHOD;  finalclass => NOT_OVERRIDABLE:FINAL_CLASS
- else virtual:
```
implOf(T, c):  # body that runs on an instance of T
  for (i,C) in classChain(T): d = declIn(C,c); if d and d.hasBody and (i == 0 or !d.private): return d
  F = [(I,d) for I in superinterfaces(T) if d = declIn(I,c) exists, not private, not static]
  among F with I in mostSpecific(all I of F) and d.hasBody: return first with hasSource, else first; else none
declIn(C, c): a method of C with a body and an override fact for c.key; else table[C + "#" + c.sig]
Q = edge.qualType if it is a source type and isSubtypeOf(Q, c.type), else none
cands = Q ? [implOf(Q,c)] + [implOf(s,c) for s in transitiveSubtypes(Q)]
          : [c if c.hasBody] + [implOf(s,c) for s in transitiveSubtypes(c.type)]
remove none and later duplicates; do NOT sort
0 => [c], NO_IMPL;  1 => it, NO_OVERRIDE if it is c else SINGLE_IMPL;  2+ => all, CHA
```
hasFn(m) = m.key in FN. inDegree(m) = over ALL edges, occurrences of m in resolve(e).targets. outDegree(m) = number of edges with caller m. reachable(m) = reachable from the roots via resolve targets, no limits, no exclusions (G4).

# 8 OUTPUT
8.1 Folder `<output.folder>/<yyyyMMdd-HHmmss>_<last name of project.root>/`: both CSVs, run.log. CSV: `,`; line end after every row; quote with `"` (inner `"` doubled) only cells containing `,` `"` tab CR LF.
8.2 Roots, ordered by folder number, typeFqn, line, seq. Whole mode: hasSource and hasBody and inDegree 0 (constructors, `<clinit>` too). Entry mode: hasSource, not lambda, matches an entry pattern. Excluded methods can be roots.
8.3 Walk: depth-first, write rows at once, cycle check per path only. Guards G1 G2 C1-C5 are part of it.
```
state, kept across roots: rows = 0; silent = 0; nesting = 0; hidden = empty stack
maxDepth = max.depth, or 512 if max.depth <= 0
frame {real, shown, line, edge data}
for root in roots:
  path[0] = {real: root, shown: root}
  descend(0)
  if limit(): break  # no more roots
descend(d):
  if d >= maxDepth: return  # C1
  for e in edges(path[d].real):
    if limit(): return
    (targets,label) = resolve(e); n = size; multi = n > 1; within = n <= expand.max.candidates
    expand = !multi or within
    written = n if within else min(n, 20)  # C5
    if multi and !within:
      remember edge e with n (for W4)
      if n > 20: W5 (first time only)
    for t in the first `written` targets:
      if limit(): return
      if !multi and t.isLambda and !onPath(t,d):  # fold: no row, no depth
        pass(d, t, path[d].shown)
        continue
      if t matches exclude.packages:  # never a row; followed unless already on the path
        mark t EXCLUDED
        if !onPath(t,d): pass(d, t, t)
        continue
      cycle = onPath(t,d)  # G1
      path[d+1] = {real: t, shown: t, line: e.line, ...}
      if t is a constructor: silent++  # no row, stays on the path
      else: write row; mark t IN_HIERARCHY; rows++; silent = 0
      if expand and !cycle: descend(d+1)
pass(d, real, shown):
  if d + nesting >= 512:  # C4
    W3 (first time only)
    return
  silent++
  saved = path[d]; path[d] = saved with real, shown replaced
  hidden.push(saved.real); nesting++
  descend(d)
  nesting--; hidden.pop(); path[d] = saved
onPath(m,d): m is the real of path[0..d] or is in hidden
limit(): max.rows > 0 and (rows >= max.rows or silent >= max.rows)  # C2 C3; first time true: W1 if rows >= max.rows, else W2
```
8.4 call-hierarchy.csv. Header `caller,callee,resolved-by,depth,call-hierarchy`. Row of frame k >= 1, cells: frame(path[k-1].real, path[k].line), label(path[k].shown), resolved-by, k, label(root), label(path[1].shown), .., label(path[k].shown), then the note if any. label(root) is always the walk's root, never path[0].shown.
resolved-by, first match: multi and within `CANDIDATE:CHA`; multi `UNEXPANDED:CHA`; hasFn(e.callee) `UNEXPANDED:LAMBDA`; NO_IMPL `UNEXPANDED:NO_IMPL`; else `RESOLVED:<label>`.
note = A, B or `A / B`.
A, first match: cycle `[UNEXPANDED:CYCLE] returns to a method already on this path`; !t.hasSource `[EXTERNAL] no source to follow`; k == maxDepth `[UNEXPANDED:DEPTH] depth limit (<maxDepth>) reached`.
B, first match: multi: `[CANDIDATE:CHA] <n> candidates: <recv text>` (tag `[UNEXPANDED:CHA]` instead if not within; append ` (only the first <written> are written as rows)` if n > written; then append ` (<x> excluded by exclude.packages and not written as rows)` if x > 0 of the first `written` targets are excluded); hasFn(e.callee): `[UNEXPANDED:LAMBDA] implemented by a lambda/method reference (which one runs is undetermined)`; NO_IMPL: `[UNEXPANDED:NO_IMPL] no implementation with a body in the source`.
Then, always, one row per Unresolved (order: folder, file path, recorded): `<caller>,<name>,UNRESOLVED:<reason>,1,(unresolved),<name>,<text>`. caller = frame(caller,line), or `<relative path>:<line>` if none. text: BINDING_FAILED `type resolution failed (missing classpath / dynamic call / etc.)`; CALLER_UNRESOLVED `caller unresolved (type resolution of the enclosing method or type failed)`.
8.5 methods.csv. Header `method,declaringType,typeKind,file,line,hasBody,inDegree,outDegree,role,reachable,unresolvedCalls,unresolvedCause,inHierarchy,absentCause`. Rows: hasSource methods except constructors, `<clinit>`, lambda nodes, methods of anonymous classes; order: folder, file path, line, seq. Booleans 1/0.
- declaringType = typeFqn; typeKind = its kind. file: relative to project.root, `/`. method = label + `(` + params + `)`, each param cut to the text after its last `.` (`Main.main(String[])`); ONLY for table methods with different keys but equal typeFqn, shown and cut params, write the full param types.
- role: in 0 and out 0 `ISOLATED`; in 0 `ENTRY_CANDIDATE`; out 0 `LEAF`; else `NORMAL`.
- unresolvedCalls = own edges with multi, NO_IMPL or hasFn(callee). unresolvedCause = for those edges in order, deduplicated, joined `;`: hasFn and not multi `[UNEXPANDED:LAMBDA] implemented by a lambda/method reference`; NO_IMPL `[UNEXPANDED:NO_IMPL] no implementation with a body in the source`; else `[CANDIDATE:CHA] <recv text>` (`[UNEXPANDED:CHA] ` if not within).
- inHierarchy = marked IN_HIERARCHY. absentCause (inHierarchy 0 only): `[EXCLUDED] excluded by exclude.packages` if marked EXCLUDED else `[NOT_REACHED] no caller row was emitted`.
8.6 Log to stdout and run.log: free-form info lines plus, in this order (WARNs only if they apply):
```
[WARN] * <n> file(s) have compile errors (the analysis ran on sources that do not build).
[WARN]    - <relative path>
[WARN] * <n> call(s) could not have their types resolved.
Collected: <source types> types / <table size> methods / <edges> edges
Entry points: <n>
```
then the cutoff WARNs (W1..W5 are names for this text, not printed). W1 W2 W3 W5: when it happens, once. W4: after the walk, if any call was remembered.
- W1 `[WARN] The row limit (<max.rows>) was reached, so the output stops here`
- W2 `[WARN] The walk passed <max.rows> constructor calls and excluded methods (exclude.packages) in a row without writing a row, so the output stops here. This uses the same limit as max.rows`
- W3 `[WARN] Skipping excluded packages hit the depth cap (512), so nothing below it is followed`
- W4 `[WARN] <s> call site(s) to <m> method(s) have more than <expand.max.candidates> runtime class candidates (expand.max.candidates), so the candidates are listed but not expanded. Raise expand.max.candidates to expand them`, then per declared callee one line of 6 spaces + `<fullsig> (<largest n> candidates, <its call sites> call site(s))`; s = remembered edges (each edge once), m = distinct callees.
- W5 `[WARN] Some calls have more than 20 CHA candidates. The rest are not written as rows (the note shows the count): <fullsig>`
fullsig = `<typeFqn>.<shown>(<params of key>)`, e.g. `t.Shape.area()`.

# 9 EXAMPLE = real reference output; match it byte for byte
Config: `project.root=proj` `exclude.packages=demo.Log` `output.encoding=UTF-8`. proj/src/demo/App.java:
```java
package demo;
import java.util.function.Supplier;
public class App {
  private final Dao dao = Dao.pick(1);
  App() { super(); }
  public static void main(String[] args) {
    new App().run(args.length);
  }
  void run(int n) {
    dao.find(n);
    Supplier<String> s = () -> name(n);
    s.get();
    Repo<String> r = new UserRepo();
    r.save("x");
    Runnable job = new Sub();
    job.run();
    missing.call();
  }
  private String name(int n) { return Log.fmt("n" + n); }
  static String tag(String s) { return s; }
}
interface Dao {
  Object find(int id);
  static Dao pick(int k) { return k > 0 ? new DbDao() : new MemDao(); }
}
class DbDao implements Dao { public Object find(int id) { return null; } }
class MemDao implements Dao { public Object find(int id) { return id; } }
interface Repo<T> { void save(T item); }
class UserRepo implements Repo<String> { public void save(String item) {} }
abstract class Base extends Thread {
  Base() { greet(); }
  abstract void greet();
}
class Sub extends Base {
  public void run() {}
  void greet() {}
}
class Log { static String fmt(String s) { return App.tag(s); } }
```
call-hierarchy.csv:
```
caller,callee,resolved-by,depth,call-hierarchy
at demo.App.main(App.java:7),App.run,RESOLVED:NO_OVERRIDE,1,App.main,App.run
at demo.App.run(App.java:10),DbDao.find,CANDIDATE:CHA,2,App.main,App.run,DbDao.find,[CANDIDATE:CHA] 2 candidates: field
at demo.App.run(App.java:10),MemDao.find,CANDIDATE:CHA,2,App.main,App.run,MemDao.find,[CANDIDATE:CHA] 2 candidates: field
at demo.App.run(App.java:11),App.name,RESOLVED:STATIC_BOUND:PRIVATE,2,App.main,App.run,App.name
at demo.Log.fmt(App.java:38),App.tag,RESOLVED:STATIC_BOUND:STATIC,3,App.main,App.run,Log.fmt,App.tag
at demo.App.run(App.java:12),Supplier.get,UNEXPANDED:LAMBDA,2,App.main,App.run,Supplier.get,[EXTERNAL] no source to follow / [UNEXPANDED:LAMBDA] implemented by a lambda/method reference (which one runs is undetermined)
at demo.App.run(App.java:14),UserRepo.save,RESOLVED:SINGLE_IMPL,2,App.main,App.run,UserRepo.save
at demo.Base.<init>(App.java:31),Sub.greet,RESOLVED:SINGLE_IMPL,4,App.main,App.run,Sub.Sub,Base.Base,Sub.greet
at demo.App.run(App.java:16),Runnable.run,CANDIDATE:CHA,2,App.main,App.run,Runnable.run,[EXTERNAL] no source to follow / [CANDIDATE:CHA] 2 candidates: local variable
at demo.App.run(App.java:16),Sub.run,CANDIDATE:CHA,2,App.main,App.run,Sub.run,[CANDIDATE:CHA] 2 candidates: local variable
at demo.App.<init>(App.java:4),Dao.pick,RESOLVED:STATIC_BOUND:STATIC,2,App.main,App.App,Dao.pick
at demo.App.run(App.java:17),call,UNRESOLVED:BINDING_FAILED,1,(unresolved),call,type resolution failed (missing classpath / dynamic call / etc.)
```
Log: `Collected: 9 types / 26 methods / 19 edges`, `Entry points: 2` (App.main, Log.<init>).
Test: keep this example under test/; run, diff the CSVs; fix code, never the expected data.

# 10 TERMINATION TEST (R0) = real reference output; match it byte for byte
Always run the tool under a time limit (`timeout 60 java ...`): this test must end with exit 0 within seconds. A hang, a StackOverflowError or a timeout = a missing section 0 guard; fix the guard, never raise the time limit.
Config A: `project.root=proj2` `entry.packages=t.T#main` `exclude.packages=t.Ex` `max.depth=5` `max.rows=30` `output.encoding=UTF-8`. proj2/src/t/T.java:
```java
package t;
public class T {
  public static void main(String[] a) {
    T t = new T();
    t.self(1);
    Ex.ping();
    new P();
    t.go();
    d1();
    Shape s = Ex.shape();
    s.area();
    new K0();
    t.last();
  }
  void self(int n) { self(n - 1); other(); }
  void other() { self(0); }
  void go() { Runnable r = () -> go(); r.run(); }
  void last() {}
  static void d1() { d2(); }
  static void d2() { d3(); }
  static void d3() { d4(); }
  static void d4() { d5(); }
  static void d5() { d6(); }
  static void d6() {}
}
class Ex {
  static void ping() { pong(); T.d6(); }
  static void pong() { ping(); }
  static Shape shape() { return null; }
}
class P { P() { new Q(); } }
class Q { Q() { new P(); T.d6(); } }
interface Shape { int area(); }
class S1 implements Shape { public int area() { return 1; } }
class S2 implements Shape { public int area() { return 2; } }
class S3 implements Shape { public int area() { T.d6(); return 3; } }
class S4 implements Shape { public int area() { return 4; } }
class K0 { K0() { new K1(); new K1(); } }
class K1 { K1() { new K2(); new K2(); } }
class K2 { K2() { new K3(); new K3(); } }
class K3 { K3() { new K4(); new K4(); } }
class K4 { K4() {} }
```
call-hierarchy.csv:
```
caller,callee,resolved-by,depth,call-hierarchy
at t.T.main(T.java:5),T.self,RESOLVED:NO_OVERRIDE,1,T.main,T.self
at t.T.self(T.java:15),T.self,RESOLVED:NO_OVERRIDE,2,T.main,T.self,T.self,[UNEXPANDED:CYCLE] returns to a method already on this path
at t.T.self(T.java:15),T.other,RESOLVED:NO_OVERRIDE,2,T.main,T.self,T.other
at t.T.other(T.java:16),T.self,RESOLVED:NO_OVERRIDE,3,T.main,T.self,T.other,T.self,[UNEXPANDED:CYCLE] returns to a method already on this path
at t.Ex.ping(T.java:27),T.d6,RESOLVED:STATIC_BOUND:STATIC,1,T.main,T.d6
at t.Q.<init>(T.java:32),T.d6,RESOLVED:STATIC_BOUND:STATIC,3,T.main,P.P,Q.Q,T.d6
at t.T.main(T.java:8),T.go,RESOLVED:NO_OVERRIDE,1,T.main,T.go
at t.T.go(T.java:17),T.go,RESOLVED:NO_OVERRIDE,2,T.main,T.go,T.go,[UNEXPANDED:CYCLE] returns to a method already on this path
at t.T.go(T.java:17),Runnable.run,UNEXPANDED:LAMBDA,2,T.main,T.go,Runnable.run,[EXTERNAL] no source to follow / [UNEXPANDED:LAMBDA] implemented by a lambda/method reference (which one runs is undetermined)
at t.T.main(T.java:9),T.d1,RESOLVED:STATIC_BOUND:STATIC,1,T.main,T.d1
at t.T.d1(T.java:19),T.d2,RESOLVED:STATIC_BOUND:STATIC,2,T.main,T.d1,T.d2
at t.T.d2(T.java:20),T.d3,RESOLVED:STATIC_BOUND:STATIC,3,T.main,T.d1,T.d2,T.d3
at t.T.d3(T.java:21),T.d4,RESOLVED:STATIC_BOUND:STATIC,4,T.main,T.d1,T.d2,T.d3,T.d4
at t.T.d4(T.java:22),T.d5,RESOLVED:STATIC_BOUND:STATIC,5,T.main,T.d1,T.d2,T.d3,T.d4,T.d5,[UNEXPANDED:DEPTH] depth limit (5) reached
at t.T.main(T.java:11),S1.area,UNEXPANDED:CHA,1,T.main,S1.area,[UNEXPANDED:CHA] 4 candidates: local variable
at t.T.main(T.java:11),S2.area,UNEXPANDED:CHA,1,T.main,S2.area,[UNEXPANDED:CHA] 4 candidates: local variable
at t.T.main(T.java:11),S3.area,UNEXPANDED:CHA,1,T.main,S3.area,[UNEXPANDED:CHA] 4 candidates: local variable
at t.T.main(T.java:11),S4.area,UNEXPANDED:CHA,1,T.main,S4.area,[UNEXPANDED:CHA] 4 candidates: local variable
```
What it proves (data rows, header not counted): rows 2, 4: G1. Row 5: G2 (excluded ping <-> pong ends; the call behind them is kept). Row 6: constructors P <-> Q end (G1 on frames without rows). Row 8: G2 for a folded lambda. Row 14: C1. Rows 15-18: C5 (4 > 3: listed, not descended, so no `T.d6` row below `S3.area`). No `T.last` row: `new K0()` opens 31 constructor frames without a row, so C3 stops the walk at 30. Log: W2, then W4 with the line `      t.Shape.area() (4 candidates, 1 call site(s))`.
Config B = A with `max.rows=6`: call-hierarchy.csv = the header + the first 6 data rows of A; log: W1; exit 0.

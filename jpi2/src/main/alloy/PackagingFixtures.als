module PackagingFixtures
open Packaging

// These selected graphs connect the policy to Java; they do not enumerate the general model's solutions.
one sig A, B, X, Y, E, M extends Library {}
one sig P extends Plugin {}
one sig UniqueA, UniqueB, Shared, UniqueP, ExtraJar, MainJar extends Filename {}

abstract sig Scenario extends Graph {}
one sig Ordinary, CoreDiamond, PluginDiamond, FilenameCollision,
    DeepChain, Cyclic, EmptyGraph, ClassifierCollision extends Scenario {}

fact Fixtures {
    Component = A + B + X + Y + P + E + M
    Graph = Scenario
    A.filename = UniqueA
    B.filename = UniqueB
    X.filename = Shared
    Y.filename = Shared
    P.filename = UniqueP
    E.filename = ExtraJar
    M.filename = MainJar

    ClassifierCollision.direct = A + P
    no ClassifierCollision.core
    ClassifierCollision.edges = A->E + P->M

    Ordinary.direct = A
    no Ordinary.core
    Ordinary.edges = A->X

    CoreDiamond.direct = A + X
    CoreDiamond.core = X
    CoreDiamond.edges = A->X

    PluginDiamond.direct = A + P
    no PluginDiamond.core
    PluginDiamond.edges = A->X + P->X

    FilenameCollision.direct = A + P
    no FilenameCollision.core
    FilenameCollision.edges = A->X + P->Y

    DeepChain.direct = A + P
    no DeepChain.core
    DeepChain.edges = A->B + B->X + P->X

    Cyclic.direct = A
    no Cyclic.core
    Cyclic.edges = A->B + B->A

    no EmptyGraph.direct + EmptyGraph.core
    no EmptyGraph.edges
}

fun names[components: set Component]: set String {
    { s: String | (A in components and s = "a") or
        (B in components and s = "b") or
        (X in components and s = "x") or
        (Y in components and s = "y") or
        (P in components and s = "p") or
        (E in components and s = "e") or (M in components and s = "m") }
}
fun roots[g: Scenario]: set String { names[g.direct] }
fun coreRoots[g: Scenario]: set String { names[g.core] }
fun aChildren[g: Scenario]: set String { names[A.(g.edges)] }
fun bChildren[g: Scenario]: set String { names[B.(g.edges)] }
fun xChildren[g: Scenario]: set String { names[X.(g.edges)] }
fun yChildren[g: Scenario]: set String { names[Y.(g.edges)] }
fun pChildren[g: Scenario]: set String { names[P.(g.edges)] }
fun eChildren[g: Scenario]: set String { names[E.(g.edges)] }
fun mChildren[g: Scenario]: set String { names[M.(g.edges)] }
fun expected[g: Scenario]: set String { names[required[g] - provided[g]] }
fun previous[g: Scenario]: set String { names[legacy[g]] }

pred Export {
    all g: Scenario | bundled[g] = required[g] - provided[g]
    some expected[Ordinary]
    "e" in expected[ClassifierCollision]
    "m" not in expected[ClassifierCollision]
    some expected[FilenameCollision] - previous[FilenameCollision]
    some previous[CoreDiamond] - expected[CoreDiamond]
    no expected[EmptyGraph]
}
run Export for 8 expect 1

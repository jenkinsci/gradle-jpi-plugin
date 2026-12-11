module Packaging

// Each component identifies an artifact by group, module, artifact name, classifier and extension, ignoring version.
// Runtime edges and artifact classifications are assumed resolved correctly.
// Provider reachability is assumed to imply availability; archive contents and Jenkins
// classloader visibility are outside this model.
abstract sig Component { filename: one Filename }
sig Library, Plugin extends Component {}
sig Filename {}
sig Graph {
    direct, core: set Component,
    edges: Component -> Component
}

fun pluginProvided[g: Graph]: set Component {
    (g.direct & Plugin).^(g.edges)
}

fun provided[g: Graph]: set Component {
    g.core.*(g.edges) + pluginProvided[g]
}

// A detached resolution expands the retained direct requests again.
fun candidates[g: Graph]: set Component {
    ((g.direct & Library) - provided[g]).*(g.edges) & Library
}

fun legacy[g: Graph]: set Component {
    candidates[g] - { c: Library |
        c.filename in (pluginProvided[g] & Library).filename }
}

fun bundled[g: Graph]: set Component {
    candidates[g] - provided[g]
}

// This contract starts from all runtime requirements, independently of seed selection.
fun required[g: Graph]: set Component {
    g.direct.*(g.edges) & Library
}

assert Complete {
    all g: Graph | required[g] in bundled[g] + provided[g]
}
assert NoProvidedLibraries {
    all g: Graph | no bundled[g] & provided[g]
}
assert ExactPackaging {
    all g: Graph | bundled[g] = required[g] - provided[g]
}
assert LegacyExcludesCore {
    all g: Graph | no legacy[g] & g.core.*(g.edges)
}
assert LegacyIsComplete {
    all g: Graph | required[g] in legacy[g] + provided[g]
}

check Complete for 6 but exactly 1 Graph expect 0
check NoProvidedLibraries for 6 but exactly 1 Graph expect 0
check ExactPackaging for 6 but exactly 1 Graph expect 0
// Expected counterexamples preserve evidence that the old policy is insufficient.
check LegacyExcludesCore for 4 but exactly 1 Graph expect 1
check LegacyIsComplete for 4 but exactly 1 Graph expect 1
run Nonempty { some g: Graph | some bundled[g] } for 4 but exactly 1 Graph expect 1
run Empty { some g: Graph | no g.direct and no bundled[g] } for 4 but exactly 1 Graph expect 1
run Cycle { some g: Graph | some iden & ^(g.edges) and some bundled[g] }
    for 4 but exactly 1 Graph expect 1

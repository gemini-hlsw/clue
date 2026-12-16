// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package clue

import grackle.DefinitionSummary
import grackle.ExecutableDocument
import grackle.FieldRef
import grackle.VariableType

/**
 * Pure helpers used by the `gql` macro to assemble and inspect GraphQL documents parsed by
 * grackle's parser. Kept macro-free (no `scala.quoted` dependency) so they can be unit-tested
 * directly, without `compileErrors`.
 */
private[clue] object GraphQLDocuments {

  // A spliced subquery always stands where a selection set goes, so replacing each splice with a
  // placeholder selection keeps the document parseable without knowing what's actually spliced in.
  // The splice's index is embedded as the field's alias so a later pass (`spliceScopes`,
  // `spliceSites`) can find which definition encloses which splice; `__typename` keeps it a legal
  // field in any selection-set position.
  private def placeholderSelection(i: Int): String = s"{ clue_splice_$i: __typename }"

  // `wrapVariableDefs` never has splices, so it keeps an unindexed, ordinary placeholder.
  private val TypenamePlaceholder = "{ __typename }"

  // The alias `placeholderSelection` embeds, read back by `spliceIndexOf`.
  private val SpliceAlias = "clue_splice_(\\d+)".r

  /** Unescape `$$` -> `$`, as in any interpolated string. */
  def unescapeDollar(part: String): String = part.replace("$$", "$")

  /**
   * The placeholder document text: `$$` unescaped in each literal part, joined with an indexed
   * placeholder selection set (`{ clue_splice_N: __typename }`, N the 0-based splice index) in
   * place of each splice.
   */
  def placeholderDocument(parts: List[String]): String =
    parts.map(unescapeDollar) match {
      case Nil          => ""
      case head :: tail =>
        head + tail.zipWithIndex.map { case (part, i) =>
          s" ${placeholderSelection(i)} $part"
        }.mkString
    }

  /**
   * Wrap a parenthesized `VariableDefs` string (e.g. `"($ep: Episode!)"`) as a parseable operation.
   */
  def wrapVariableDefs(defs: String): String = s"query $defs $TypenamePlaceholder"

  /**
   * The variables declared by every operation in `doc`, keyed by name (without the `$`), flattened
   * into one map (a later operation's declaration for a repeated name wins). A shorthand query, or
   * a document with only fragments, declares none. Fragments before the operation don't affect
   * this.
   *
   * A document may contain more than one operation (clue's own clients select one by
   * `operationName`, see `core/src/main/scala/clue/clients.scala`), so this flattened view is too
   * coarse to check a splice against — use `spliceScopes` for that. `headerVariables` remains
   * useful for a single-operation document (as `wrapVariableDefs` always produces), and as the
   * defensive fallback for a splice `spliceScopes` couldn't place.
   */
  def headerVariables(doc: ExecutableDocument): Map[String, VariableType] =
    operations(doc).flatMap(_.variables).map(v => v.name -> v.tpe).toMap

  private def operations(doc: ExecutableDocument): List[DefinitionSummary.Operation] =
    doc.definitions.collect { case op: DefinitionSummary.Operation => op }

  private def fragments(doc: ExecutableDocument): List[DefinitionSummary.Fragment] =
    doc.definitions.collect { case fd: DefinitionSummary.Fragment => fd }

  private def declaredVariables(op: DefinitionSummary.Operation): Map[String, VariableType] =
    op.variables.map(v => v.name -> v.tpe).toMap

  private def operationLabel(op: DefinitionSummary.Operation): String =
    op.name.fold("operation")(n => s"operation [$n]")

  // Splice index of a placeholder field (`{ clue_splice_N: __typename }`), if `f` is one.
  private def spliceIndexOf(f: FieldRef): Option[Int] =
    (f.name, f.alias) match {
      case ("__typename", Some(SpliceAlias(n))) => Some(n.toInt)
      case _                                    => None
    }

  // Every placeholder field's splice index found in `defn`, at any depth. Fragment spreads are not
  // followed: a spread's target is a definition of its own.
  private def spliceIndices(defn: DefinitionSummary): List[Int] =
    defn.fields.flatMap(spliceIndexOf)

  // The variables safe to assume in scope inside a fragment definition: those every operation in
  // `doc` declares, with the same type. A fragment must be valid wherever it's spread, so only a
  // variable every operation declares identically can be assumed available; with a single
  // operation, that intersection is exactly that operation's variables (today's single-operation
  // behaviour). With no operations at all (e.g. a subquery's own document, or a fragment-only
  // document), there is nothing to intersect, so nothing is in scope.
  private def fragmentScope(doc: ExecutableDocument): Map[String, VariableType] =
    operations(doc).map(declaredVariables) match {
      case Nil          => Map.empty
      case head :: tail =>
        tail.foldLeft(head)((scope, vars) =>
          scope.filter { case (k, v) => vars.get(k).contains(v) }
        )
    }

  /**
   * The GraphQL variables in scope for each splice in `doc`, keyed by splice index (as embedded by
   * `placeholderDocument`). A splice inside an operation's own selection set sees that operation's
   * own declared variables only — so in `query A(...) $Sub query B { ... }`, `$Sub`'s requirements
   * are checked against `A`'s declarations, not `B`'s. A splice inside a fragment definition sees
   * `fragmentScope`, the intersection of every operation's variables.
   *
   * A splice that lands in neither (shouldn't happen — every splice sits inside some operation's or
   * fragment's selection set) is simply absent from the result; the caller falls back to
   * `headerVariables` for any index missing here.
   */
  def spliceScopes(doc: ExecutableDocument): Map[Int, Map[String, VariableType]] = {
    val fragScope = fragmentScope(doc)
    doc.definitions.flatMap { defn =>
      val scope = defn match {
        case op: DefinitionSummary.Operation => declaredVariables(op)
        case _: DefinitionSummary.Fragment   => fragScope
      }
      spliceIndices(defn).map(_ -> scope)
    }.toMap
  }

  /**
   * A human-readable label for the definition enclosing each splice in `doc`, keyed by splice
   * index: `operation [Name]` for a named operation, `operation` for an unnamed one (including a
   * shorthand query), `fragment [Name]` for a splice inside a fragment definition. Used to name the
   * "declaration site" in the macro's caller-check errors.
   */
  def spliceSites(doc: ExecutableDocument): Map[Int, String] =
    doc.definitions.flatMap { defn =>
      val label = defn match {
        case op: DefinitionSummary.Operation => operationLabel(op)
        case fd: DefinitionSummary.Fragment  => s"fragment [${fd.name}]"
      }
      spliceIndices(defn).map(_ -> label)
    }.toMap

  /**
   * GraphQL "is variable usage allowed": `declared` must be usable where `required` is expected,
   * recursively per https://spec.graphql.org/October2021/#IsVariableUsageAllowed
   * (`AreTypesCompatible`).
   *
   * The spec's extra relaxation — a nullable variable is allowed at a non-null location when either
   * side has a non-null default value — is deliberately not implemented here, since neither side is
   * available to this check. That only makes this check stricter than the spec, never looser.
   */
  def usableAs(declared: VariableType, required: VariableType): Boolean =
    (declared, required) match {
      case (d, r) if r.nonNull && !d.nonNull                      => false
      case (VariableType.ListOf(d, _), VariableType.ListOf(r, _)) => usableAs(d, r)
      case (VariableType.Named(d, _), VariableType.Named(r, _))   => d == r
      case _                                                      => false
    }

  // The variables `defn` references directly, including those required by the subqueries it splices.
  private def directVariables(
    defn:               DefinitionSummary,
    spliceRequirements: Map[Int, Set[String]]
  ): Set[String] =
    defn.usedVariables ++ spliceIndices(defn).flatMap(spliceRequirements.getOrElse(_, Set.empty))

  /**
   * Variables an operation declares but never uses, per GraphQL's "All Variables Used". A variable
   * counts as used when the operation references it, when a fragment the operation transitively
   * spreads references it, or when a subquery spliced inside either requires it
   * (`spliceRequirements`, keyed by splice index as embedded by `placeholderDocument`). Returns
   * (operation label, variable name) pairs, the label matching `spliceSites`' wording (`operation
   * [Name]` / `operation`), in document order.
   */
  def unusedVariables(
    doc:                ExecutableDocument,
    spliceRequirements: Map[Int, Set[String]]
  ): List[(String, String)] = {
    val fragmentsByName: Map[String, DefinitionSummary.Fragment] =
      fragments(doc).map(fd => fd.name -> fd).toMap

    // The variables `defn` and everything it transitively spreads (guarded against cycles) counts
    // as using, including what any splice inside requires.
    def usedBy(defn: DefinitionSummary, visited: Set[String]): Set[String] =
      defn.fragmentSpreads.keySet
        .diff(visited)
        .flatMap(name => fragmentsByName.get(name).toList.flatMap(usedBy(_, visited + name)))
        ++ directVariables(defn, spliceRequirements)

    operations(doc).flatMap { op =>
      val used = usedBy(op, Set.empty)
      op.variables.map(_.name).filterNot(used).map(operationLabel(op) -> _)
    }.distinct
  }

  /**
   * Every variable `doc` references: directly, through any fragment it defines, or through a
   * subquery it splices. A subquery declares its variables in `type VariableDefs` rather than in
   * the document, so subtracting this from the declared set finds the unused ones. Fragment
   * reachability is not considered here (a reference from an unspread fragment still counts), which
   * can only under-report.
   */
  def referencedVariables(
    doc:                ExecutableDocument,
    spliceRequirements: Map[Int, Set[String]]
  ): Set[String] =
    doc.definitions.flatMap(directVariables(_, spliceRequirements)).toSet

  /**
   * Fragments defined in `doc` but never spread anywhere in it ("Fragments Must Be Used").
   *
   * Known false negative (unchanged from before the rebase): this is "defined minus spread", with
   * no reachability step from an operation. A closed cycle of fragments that spread each other but
   * that nothing else spreads (e.g. `fragment a { ...b } fragment b { ...a }`, neither reachable
   * from any operation) is therefore not reported. Deliberately not implemented.
   */
  def unusedFragments(doc: ExecutableDocument): List[String] = {
    val spread: Set[String] = doc.definitions.flatMap(_.fragmentSpreads.keySet).toSet
    fragments(doc).map(_.name).filterNot(spread)
  }
}

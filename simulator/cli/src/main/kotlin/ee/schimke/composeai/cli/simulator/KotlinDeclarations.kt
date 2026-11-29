@file:OptIn(kotlin.contracts.ExperimentalContracts::class)

package ee.schimke.composeai.cli.simulator

import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmConstructor
import kotlin.metadata.KmContract
import kotlin.metadata.KmEffectExpression
import kotlin.metadata.KmFunction
import kotlin.metadata.KmPackage
import kotlin.metadata.KmProperty
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeAlias
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.KmTypeProjection
import kotlin.metadata.KmValueParameter
import kotlin.metadata.Modality
import kotlin.metadata.Visibility
import kotlin.metadata.declaresDefaultValue
import kotlin.metadata.isConst
import kotlin.metadata.isData
import kotlin.metadata.isDefinitelyNonNull
import kotlin.metadata.isExternal
import kotlin.metadata.isFunInterface
import kotlin.metadata.isInfix
import kotlin.metadata.isInline
import kotlin.metadata.isInner
import kotlin.metadata.isLateinit
import kotlin.metadata.isNegated
import kotlin.metadata.isNullCheckPredicate
import kotlin.metadata.isNullable
import kotlin.metadata.isOperator
import kotlin.metadata.isReified
import kotlin.metadata.isSuspend
import kotlin.metadata.isValue
import kotlin.metadata.isVar
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.Metadata
import kotlin.metadata.kind
import kotlin.metadata.modality
import kotlin.metadata.visibility

/**
 * A class file's declarations as Kotlin sees them, from its `@kotlin.Metadata`: what the JVM
 * descriptors leave out (nullability, generic arguments, `suspend`, parameter names, default
 * arguments, sealed subclasses). [header] is the class's own declaration; [members] holds one entry
 * per declaration other files can reach, so an added one shows as an entry the old set lacks and a
 * changed one as an entry gone from it. [abstract] are those of [members] an implementation must
 * provide; [names] maps each to the name other files call it by, for overloads.
 */
internal class KotlinDeclarations(
  val header: String,
  val members: Set<String>,
  val abstract: Set<String>,
  val names: Map<String, String>,
  /** A class's supertypes, as internal names (`a/b/C`, nested `a/b/C$D`); none for a file's. */
  val supertypes: List<String> = emptyList(),
) {
  /** Whether these are a file's top-level declarations, which the package's other files share. */
  val topLevel: Boolean
    get() = header == "file" || header.startsWith("part ")

  companion object {
    /**
     * The declarations in a `@kotlin.Metadata` annotation's values ([values], by the annotation's
     * own names: `k`, `mv`, `d1`, …), or null when the metadata cannot be read (a newer
     * compiler's).
     */
    fun of(values: Map<String, Any?>): KotlinDeclarations? {
      val metadata =
        Metadata(
          kind = values["k"] as? Int,
          metadataVersion = values["mv"] as? IntArray,
          data1 = (values["d1"] as? List<*>)?.map { it as String }?.toTypedArray(),
          data2 = (values["d2"] as? List<*>)?.map { it as String }?.toTypedArray(),
          extraString = values["xs"] as? String,
          packageName = values["pn"] as? String,
          extraInt = values["xi"] as? Int,
        )
      val read =
        try {
          KotlinClassMetadata.readLenient(metadata)
        } catch (_: Exception) {
          return null
        }
      return when (read) {
        is KotlinClassMetadata.Class -> of(read.kmClass)
        is KotlinClassMetadata.FileFacade -> of("file", read.kmPackage)
        is KotlinClassMetadata.MultiFileClassPart ->
          of("part ${read.facadeClassName}", read.kmPackage)
        is KotlinClassMetadata.MultiFileClassFacade ->
          KotlinDeclarations("facade ${read.partClassNames}", emptySet(), emptySet(), emptyMap())
        // A lambda's class: the file's own.
        is KotlinClassMetadata.SyntheticClass ->
          KotlinDeclarations("synthetic", emptySet(), emptySet(), emptyMap())
        is KotlinClassMetadata.Unknown -> null
      }
    }

    private fun of(kmClass: KmClass): KotlinDeclarations {
      val params = kmClass.typeParameters
      // An enum's entries and a sealed type's subclasses are what an exhaustive `when` elsewhere
      // matches, so either changing is a change to the class's own declaration.
      val header =
        listOf(
            "class ${kmClass.name}",
            kmClass.kind.name,
            kmClass.visibility.name,
            kmClass.modality.name,
            flags(
              "data" to kmClass.isData,
              "value" to kmClass.isValue,
              "inner" to kmClass.isInner,
              "fun" to kmClass.isFunInterface,
            ),
            typeParameters(params),
            kmClass.supertypes.joinToString(",") { type(it, params) },
            "sealed=${kmClass.sealedSubclasses.sorted()}",
            "entries=${kmClass.kmEnumEntries.map { it.name }}",
            "companion=${kmClass.companionObject}",
            "underlying=${kmClass.inlineClassUnderlyingType?.let { type(it, params) }}",
          )
          .joinToString(" ")
      val declarations = Declarations(params)
      kmClass.constructors.forEach(declarations::constructor)
      kmClass.functions.forEach(declarations::function)
      kmClass.properties.forEach(declarations::property)
      kmClass.typeAliases.forEach(declarations::typeAlias)
      val supertypes =
        kmClass.supertypes
          .mapNotNull { (it.classifier as? KmClassifier.Class)?.name }
          .map { it.replace('.', '$') }
      return declarations.build(header, supertypes)
    }

    private fun of(header: String, kmPackage: KmPackage): KotlinDeclarations {
      val declarations = Declarations(emptyList())
      kmPackage.functions.forEach(declarations::function)
      kmPackage.properties.forEach(declarations::property)
      kmPackage.typeAliases.forEach(declarations::typeAlias)
      return declarations.build(header)
    }

    /** What only the declaring file (or class) reaches. */
    private fun hidden(visibility: Visibility) =
      visibility == Visibility.PRIVATE ||
        visibility == Visibility.PRIVATE_TO_THIS ||
        visibility == Visibility.LOCAL

    private class Declarations(private val classParams: List<KmTypeParameter>) {
      private val members = LinkedHashSet<String>()
      private val abstract = HashSet<String>()
      private val names = HashMap<String, String>()

      private fun add(name: String, member: String, modality: Modality? = null) {
        members += member
        names[member] = name
        if (modality == Modality.ABSTRACT) abstract += member
      }

      fun constructor(c: KmConstructor) {
        if (hidden(c.visibility)) return
        add(
          "<init>",
          "constructor ${c.visibility.name} (${parameters(c.valueParameters, classParams)})",
        )
      }

      fun function(f: KmFunction) {
        if (hidden(f.visibility)) return
        val params = classParams + f.typeParameters
        add(
          f.name,
          listOf(
              "fun ${f.name}",
              f.visibility.name,
              f.modality.name,
              f.kind.name,
              flags(
                "suspend" to f.isSuspend,
                "inline" to f.isInline,
                "operator" to f.isOperator,
                "infix" to f.isInfix,
                "external" to f.isExternal,
              ),
              typeParameters(f.typeParameters, classParams),
              "receiver=${f.receiverParameterType?.let { type(it, params) }}",
              "(${parameters(f.valueParameters, params)})",
              type(f.returnType, params),
              // A caller's smart casts rest on it (`returns() implies (x != null)`).
              "contract=${f.contract?.let { contract(it, params) }}",
            )
            .joinToString(" "),
          f.modality,
        )
      }

      fun property(p: KmProperty) {
        if (hidden(p.visibility)) return
        val params = classParams + p.typeParameters
        add(
          p.name,
          listOf(
              "val ${p.name}",
              p.visibility.name,
              p.modality.name,
              p.kind.name,
              flags(
                "var" to p.isVar,
                "const" to p.isConst,
                "lateinit" to p.isLateinit,
                // A `private set` is a setter other files cannot call.
                "settable" to (p.isVar && !hidden(p.setter?.visibility ?: p.visibility)),
              ),
              typeParameters(p.typeParameters, classParams),
              "receiver=${p.receiverParameterType?.let { type(it, params) }}",
              type(p.returnType, params),
            )
            .joinToString(" "),
          p.modality,
        )
      }

      fun typeAlias(t: KmTypeAlias) {
        if (hidden(t.visibility)) return
        val params = classParams + t.typeParameters
        add(
          t.name,
          "typealias ${t.name} ${typeParameters(t.typeParameters, classParams)} = " +
            type(t.underlyingType, params),
        )
      }

      fun build(header: String, supertypes: List<String> = emptyList()) =
        KotlinDeclarations(header, members, abstract, names, supertypes)
    }

    private fun contract(contract: KmContract, params: List<KmTypeParameter>): String =
      contract.effects.joinToString("; ") { effect ->
        "${effect.type.name} ${effect.invocationKind?.name} " +
          effect.constructorArguments.joinToString(",", "(", ")") { expression(it, params) } +
          " implies " +
          (effect.conclusion?.let { expression(it, params) } ?: "-")
      }

    private fun expression(e: KmEffectExpression, params: List<KmTypeParameter>): String =
      listOf(
          if (e.isNegated) "!" else "",
          if (e.isNullCheckPredicate) "null?" else "",
          "p${e.parameterIndex}",
          "=${e.constantValue?.value}",
          "is ${e.isInstanceType?.let { type(it, params) }}",
          e.andArguments.joinToString(" && ", "[", "]") { expression(it, params) },
          e.orArguments.joinToString(" || ", "[", "]") { expression(it, params) },
        )
        .joinToString(" ")

    private fun flags(vararg flags: Pair<String, Boolean>) =
      flags.filter { it.second }.joinToString(",", "[", "]") { it.first }

    private fun parameters(parameters: List<KmValueParameter>, typeParams: List<KmTypeParameter>) =
      parameters.joinToString(", ") { p ->
        val type =
          p.varargElementType?.let { "vararg ${type(it, typeParams)}" } ?: type(p.type, typeParams)
        "${p.name}: $type" + if (p.declaresDefaultValue) " = …" else ""
      }

    private fun typeParameters(
      params: List<KmTypeParameter>,
      outer: List<KmTypeParameter> = emptyList(),
    ): String {
      if (params.isEmpty()) return "<>"
      val all = outer + params
      return params.joinToString(", ", "<", ">") { p ->
        val bounds = p.upperBounds.joinToString(" & ") { type(it, all) }
        "${if (p.isReified) "reified " else ""}${p.variance.name} ${p.name}: $bounds"
      }
    }

    /**
     * [type] as source would spell it; a type parameter by its name rather than its id, which
     * depends on how many the enclosing declarations have.
     */
    private fun type(type: KmType, params: List<KmTypeParameter>): String {
      val classifier =
        when (val c = type.classifier) {
          is KmClassifier.Class -> c.name
          is KmClassifier.TypeAlias -> c.name
          is KmClassifier.TypeParameter -> params.firstOrNull { it.id == c.id }?.name ?: "#${c.id}"
        }
      val arguments =
        if (type.arguments.isEmpty()) ""
        else type.arguments.joinToString(", ", "<", ">") { projection(it, params) }
      val outer = type.outerType?.let { "${type(it, params)}." } ?: ""
      // `T & Any`: a type parameter's definitely non-null use.
      val nullability =
        when {
          type.isNullable -> "?"
          type.isDefinitelyNonNull -> " & Any"
          else -> ""
        }
      val rendered = "$outer$classifier$arguments$nullability"
      // A platform type (`String!`, from Java) is its bounds; `String` alone has a null check.
      return type.flexibleTypeUpperBound?.let { "($rendered..${type(it.type, params)})" }
        ?: rendered
    }

    private fun projection(projection: KmTypeProjection, params: List<KmTypeParameter>): String {
      val type = projection.type ?: return "*"
      return "${projection.variance?.name} ${type(type, params)}"
    }
  }
}

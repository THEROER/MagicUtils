package dev.ua.theroer.magicutils.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;

import dev.ua.theroer.magicutils.processor.ConfigSchemaJson.Entry;

/**
 * A config field's catalog type, allowed values and default, as the runtime
 * ({@code ConfigFieldMapper}, {@code EnumAdapter}) reads and writes it.
 */
final class ConfigSchemaTypes {
    private static final Set<String> INTS = Set.of(
            "java.lang.Byte", "java.lang.Short", "java.lang.Integer", "java.lang.Long");
    private static final Set<String> FLOATS = Set.of("java.lang.Float", "java.lang.Double");
    /** Stored as MiniMessage by the platforms' ComponentAdapter. */
    static final String COMPONENT = "net.kyori.adventure.text.Component";

    private final ProcessingEnvironment env;
    private final Types types;
    private final ConfigSchemaDefaults defaults;

    ConfigSchemaTypes(ProcessingEnvironment env) {
        this.env = env;
        this.types = env.getTypeUtils();
        this.defaults = new ConfigSchemaDefaults(env);
    }

    TypeElement typeElement(TypeMirror t) {
        if (t == null || t.getKind() != TypeKind.DECLARED) {
            return null;
        }
        Element e = types.asElement(t);
        return e instanceof TypeElement ? (TypeElement) e : null;
    }

    Entry entry(VariableElement field, List<String> path) {
        Entry e = new Entry();
        e.path = path;
        e.category = path.get(0);
        TypeMirror t = field.asType();
        e.type = typeName(t);
        List<String> constants = enumConstants(t.getKind() == TypeKind.DECLARED ? t : null);
        if (constants == null) {
            constants = enumConstants(elementType(t));
        }
        if (constants != null) {
            e.enumValues = constants;
            e.valueSource = "inline";
        }
        e.defaultValue = defaults.of(field, e.type);
        if (isComponent(t) || isComponent(elementType(t))) {
            e.markup = "minimessage";
        }
        return e;
    }

    /** An Adventure Component (or a subtype): a MiniMessage string in the file. */
    boolean isComponent(TypeMirror t) {
        return t != null && t.getKind() == TypeKind.DECLARED && isA(t, COMPONENT);
    }

    /** bool, int, float, string, enum, list&lt;T&gt;, map; unknown for adapter-serialized types. */
    String typeName(TypeMirror t) {
        switch (t.getKind()) {
            case BOOLEAN:
                return "bool";
            case BYTE:
            case SHORT:
            case INT:
            case LONG:
                return "int";
            case FLOAT:
            case DOUBLE:
                return "float";
            case CHAR:
                return "string";
            case DECLARED:
                break;
            default:
                return "unknown";
        }
        TypeElement el = typeElement(t);
        String name = el.getQualifiedName().toString();
        if (name.equals("java.lang.Boolean")) {
            return "bool";
        }
        if (INTS.contains(name)) {
            return "int";
        }
        if (FLOATS.contains(name)) {
            return "float";
        }
        if (name.equals("java.lang.String") || name.equals("java.lang.Character") || isComponent(t)) {
            return "string";
        }
        if (el.getKind() == ElementKind.ENUM) {
            return "enum";
        }
        if (isA(t, "java.util.Collection")) {
            TypeMirror item = elementType(t);
            return "list<" + (item == null ? "unknown" : typeName(item)) + ">";
        }
        if (isA(t, "java.util.Map") || ConfigSchemaProcessor.mirror(el, "ConfigSerializable") != null) {
            return "map";
        }
        return "unknown";
    }

    private boolean isA(TypeMirror t, String erasedSuper) {
        TypeElement sup = env.getElementUtils().getTypeElement(erasedSuper);
        return sup != null && types.isAssignable(types.erasure(t), types.erasure(sup.asType()));
    }

    /** The item type of a collection field; null when raw or not a collection. */
    private TypeMirror elementType(TypeMirror t) {
        if (t.getKind() != TypeKind.DECLARED || !isA(t, "java.util.Collection")) {
            return null;
        }
        TypeElement collection = env.getElementUtils().getTypeElement("java.util.Collection");
        for (TypeMirror s : supertypesIncluding(t)) {
            if (types.isSameType(types.erasure(s), types.erasure(collection.asType()))) {
                List<? extends TypeMirror> args = ((DeclaredType) s).getTypeArguments();
                if (args.size() == 1 && args.get(0).getKind() == TypeKind.DECLARED) {
                    return args.get(0);
                }
                return null;
            }
        }
        return null;
    }

    private List<TypeMirror> supertypesIncluding(TypeMirror t) {
        List<TypeMirror> out = new ArrayList<>();
        List<TypeMirror> queue = new ArrayList<>();
        queue.add(t);
        while (!queue.isEmpty()) {
            TypeMirror next = queue.remove(0);
            out.add(next);
            queue.addAll(types.directSupertypes(next));
        }
        return out;
    }

    /** Enum constant names (what EnumAdapter writes), or null for a non-enum. */
    private List<String> enumConstants(TypeMirror t) {
        TypeElement el = typeElement(t);
        if (el == null || el.getKind() != ElementKind.ENUM) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Element member : el.getEnclosedElements()) {
            if (member.getKind() == ElementKind.ENUM_CONSTANT) {
                out.add(member.getSimpleName().toString());
            }
        }
        return out;
    }
}

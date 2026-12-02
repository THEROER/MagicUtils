package dev.ua.theroer.magicutils.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;

import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.Trees;

/**
 * The default a config field writes when its key is missing, in the runtime's order:
 * the field's initializer, else {@code @DefaultValue}, else the primitive's zero. Only
 * constant expressions are evaluated (literals, constants, enum constants, collection
 * factories of those); anything computed leaves the default out.
 */
final class ConfigSchemaDefaults {
    /** The initializer is code the processor does not evaluate. */
    private static final Object UNKNOWN = new Object();
    /** No initializer, or {@code null}: the runtime falls back to {@code @DefaultValue}. */
    private static final Object ABSENT = new Object();

    private static final Set<String> LIST_FACTORIES = Set.of(
            "java.util.List.of", "java.util.Set.of", "java.util.Arrays.asList",
            "java.util.Collections.singletonList", "java.util.Collections.singleton",
            "java.util.Collections.emptyList", "java.util.Collections.emptySet");

    private final Trees trees;

    ConfigSchemaDefaults(ProcessingEnvironment env) {
        Trees t;
        try {
            t = Trees.instance(env);
        } catch (IllegalArgumentException | NoClassDefFoundError e) {
            // Not javac (or a wrapped environment): initializers are not readable.
            t = null;
        }
        this.trees = t;
    }

    Object of(VariableElement field, String type) {
        Object init = initializer(field);
        if (init == UNKNOWN) {
            return null;
        }
        if (init != ABSENT) {
            return coerce(init, type);
        }
        AnnotationMirror dv = ConfigSchemaProcessor.mirror(field, "DefaultValue");
        String text = ConfigSchemaProcessor.string(dv, "value");
        if (dv != null && ConfigSchemaProcessor.raw(dv, "provider") != null) {
            return null;
        }
        if (text != null && !text.isEmpty()) {
            return parse(text, type);
        }
        if (field.asType().getKind().isPrimitive()) {
            switch (field.asType().getKind()) {
                case BOOLEAN: return Boolean.FALSE;
                case FLOAT:
                case DOUBLE: return 0.0d;
                case CHAR: return null;
                default: return 0L;
            }
        }
        return null;
    }

    private Object initializer(VariableElement field) {
        Object constant = field.getConstantValue();
        if (constant != null) {
            return constant;
        }
        if (trees == null) {
            return UNKNOWN;
        }
        TreePath path = trees.getPath(field);
        if (path == null || !(path.getLeaf() instanceof VariableTree)) {
            // A field of a compiled superclass: its initializer is not in the source.
            return UNKNOWN;
        }
        ExpressionTree init = ((VariableTree) path.getLeaf()).getInitializer();
        if (init == null) {
            return ABSENT;
        }
        Object v = eval(new TreePath(path, init));
        return v == null ? ABSENT : v;
    }

    /** A Boolean, Number, String, List of those, null (the literal), or UNKNOWN. */
    private Object eval(TreePath path) {
        Tree leaf = path.getLeaf();
        switch (leaf.getKind()) {
            case NULL_LITERAL:
                return null;
            case BOOLEAN_LITERAL:
            case INT_LITERAL:
            case LONG_LITERAL:
            case FLOAT_LITERAL:
            case DOUBLE_LITERAL:
            case STRING_LITERAL:
                return ((LiteralTree) leaf).getValue();
            case CHAR_LITERAL:
                return String.valueOf(((LiteralTree) leaf).getValue());
            case PARENTHESIZED:
                return eval(new TreePath(path, ((ParenthesizedTree) leaf).getExpression()));
            case UNARY_MINUS:
            case UNARY_PLUS: {
                Object v = eval(new TreePath(path, ((UnaryTree) leaf).getExpression()));
                if (!(v instanceof Number)) {
                    return UNKNOWN;
                }
                if (leaf.getKind() == Tree.Kind.UNARY_PLUS) {
                    return v;
                }
                return v instanceof Double || v instanceof Float
                        ? (Object) (-((Number) v).doubleValue()) : (Object) (-((Number) v).longValue());
            }
            case IDENTIFIER:
            case MEMBER_SELECT: {
                Element e = trees.getElement(path);
                if (e != null && e.getKind() == ElementKind.ENUM_CONSTANT) {
                    return e.getSimpleName().toString();
                }
                if (e instanceof VariableElement && ((VariableElement) e).getConstantValue() != null) {
                    return ((VariableElement) e).getConstantValue();
                }
                return UNKNOWN;
            }
            case METHOD_INVOCATION: {
                Element e = trees.getElement(path);
                if (!(e instanceof ExecutableElement)) {
                    return UNKNOWN;
                }
                String owner = ((TypeElement) e.getEnclosingElement()).getQualifiedName().toString();
                if (!LIST_FACTORIES.contains(owner + "." + e.getSimpleName())) {
                    return UNKNOWN;
                }
                return list(path, ((MethodInvocationTree) leaf).getArguments());
            }
            case NEW_CLASS: {
                NewClassTree nc = (NewClassTree) leaf;
                Element type = trees.getElement(new TreePath(path, nc.getIdentifier()));
                if (nc.getClassBody() != null || !(type instanceof TypeElement) || !isCollection((TypeElement) type)) {
                    return UNKNOWN;
                }
                if (nc.getArguments().isEmpty()) {
                    return new ArrayList<>();
                }
                if (nc.getArguments().size() != 1) {
                    return UNKNOWN;
                }
                Object arg = eval(new TreePath(path, nc.getArguments().get(0)));
                // new ArrayList<>(16) is a capacity, not content.
                return arg instanceof Number ? new ArrayList<>() : arg instanceof List ? arg : UNKNOWN;
            }
            default:
                return UNKNOWN;
        }
    }

    private Object list(TreePath parent, List<? extends ExpressionTree> args) {
        List<Object> out = new ArrayList<>();
        for (ExpressionTree a : args) {
            Object v = eval(new TreePath(parent, a));
            if (v == UNKNOWN || v == null || v instanceof List) {
                return UNKNOWN;
            }
            out.add(v);
        }
        return out;
    }

    private static boolean isCollection(TypeElement type) {
        for (TypeElement t = type; t != null; ) {
            for (javax.lang.model.type.TypeMirror i : t.getInterfaces()) {
                String n = ((TypeElement) ((DeclaredType) i).asElement()).getQualifiedName().toString();
                if (n.equals("java.util.Collection") || n.equals("java.util.List") || n.equals("java.util.Set")) {
                    return true;
                }
            }
            javax.lang.model.type.TypeMirror sup = t.getSuperclass();
            t = sup.getKind() == TypeKind.DECLARED ? (TypeElement) ((DeclaredType) sup).asElement() : null;
        }
        return false;
    }

    /** As {@code ConfigFieldMapper#parseValue}: numbers and booleans typed, the rest as text. */
    private static Object parse(String text, String type) {
        try {
            switch (type) {
                case "int": return Long.parseLong(text.trim());
                case "float": return Double.parseDouble(text.trim());
                case "bool": return Boolean.parseBoolean(text.trim());
                default: return type.startsWith("list<") || type.equals("map") || type.equals("unknown") ? null : text;
            }
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The evaluated initializer as the catalog type writes it; null when it does not fit. */
    private static Object coerce(Object v, String type) {
        if (type.equals("float") && v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        if (type.equals("int") && v instanceof Number && !(v instanceof Double || v instanceof Float)) {
            return ((Number) v).longValue();
        }
        if (type.equals("bool") && v instanceof Boolean) {
            return v;
        }
        if ((type.equals("string") || type.equals("enum")) && (v instanceof String || v instanceof Character)) {
            return v.toString();
        }
        if (type.startsWith("list<") && v instanceof List) {
            return v;
        }
        return null;
    }
}

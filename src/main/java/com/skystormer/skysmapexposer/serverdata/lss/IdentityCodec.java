// From LOD Server Support (https://github.com/VoX/lod-server-support), Copyright (c) 2026 VoX, MIT License.
// Only the package and the comments were changed. See THIRD-PARTY-NOTICES.
package com.skystormer.skysmapexposer.serverdata.lss;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The text form of a block state or biome in what the server sends: {@code namespace:path[k1=v1,k2=v2]}, with all
 * properties, sorted by name and without spaces. Without properties, and for a biome, it is just {@code
 * namespace:path}. By name, and not by number, it means the same in every version of the game.
 *
 * <p>Names in Minecraft can't have any of {@code [ ] , =} or a space in them, so nothing needs escaping. {@link
 * #validate} checks that, so an odd name of a mod's is refused instead of being read as something else.
 *
 * <p>{@link #parse} takes only this exact form. Otherwise the same block could be written in two ways.
 */
public final class IdentityCodec {
    private IdentityCodec() {}

    /** A parsed identity: {@code name} is {@code namespace:path}; properties sorted. */
    public record ParsedIdentity(String name, List<Map.Entry<String, String>> properties) {}

    /** Puts the text together from a name ({@code namespace:path}) and its properties, in any order, and checks it. */
    public static String canonical(String name, Map<String, String> properties) {
        String identity;
        if (properties == null || properties.isEmpty()) {
            identity = name;
        } else {
            var sorted = new TreeMap<>(properties);
            var sb = new StringBuilder(name).append('[');
            boolean first = true;
            for (var e : sorted.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    // Else the text would say "null", which looks like a name.
                    throw new IllegalArgumentException("null property key/value for " + name);
                }
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            identity = sb.append(']').toString();
        }
        validate(identity);
        return identity;
    }

    /** Throws {@link IllegalArgumentException} unless {@code identity} is in the exact form. */
    public static void validate(String identity) {
        parse(identity);
    }

    /**
     * Reads the text form. Throws {@link IllegalArgumentException} for anything else: a {@code :} missing or too
     * many, an empty part, a letter that is not allowed, an empty {@code []}, or properties that are out of order
     * or there twice.
     */
    public static ParsedIdentity parse(String identity) {
        if (identity == null || identity.isEmpty()) {
            throw new IllegalArgumentException("empty identity");
        }
        int bracket = identity.indexOf('[');
        String name = bracket < 0 ? identity : identity.substring(0, bracket);

        int colon = name.indexOf(':');
        if (colon <= 0 || colon != name.lastIndexOf(':') || colon == name.length() - 1) {
            throw new IllegalArgumentException("identity name needs exactly one interior ':': " + identity);
        }
        checkCharset(name, 0, colon, NAMESPACE_CHARS, "namespace", identity);
        checkCharset(name, colon + 1, name.length(), PATH_CHARS, "path", identity);

        if (bracket < 0) {
            return new ParsedIdentity(name, List.of());
        }
        if (identity.charAt(identity.length() - 1) != ']') {
            throw new IllegalArgumentException("unterminated property list: " + identity);
        }
        String body = identity.substring(bracket + 1, identity.length() - 1);
        if (body.isEmpty()) {
            throw new IllegalArgumentException("empty property list must be the bare form: " + identity);
        }
        var props = new ArrayList<Map.Entry<String, String>>();
        String previousKey = null;
        for (String pair : body.split(",", -1)) {
            int eq = pair.indexOf('=');
            if (eq <= 0 || eq != pair.lastIndexOf('=') || eq == pair.length() - 1) {
                throw new IllegalArgumentException("malformed property '" + pair + "' in: " + identity);
            }
            String key = pair.substring(0, eq);
            String value = pair.substring(eq + 1);
            checkCharset(key, 0, key.length(), PROP_NAME_CHARS, "property name", identity);
            checkCharset(value, 0, value.length(), PROP_VALUE_CHARS, "property value", identity);
            if (previousKey != null && previousKey.compareTo(key) >= 0) {
                throw new IllegalArgumentException("property names not strictly ascending at '"
                        + key + "' in: " + identity);
            }
            previousKey = key;
            props.add(Map.entry(key, value));
        }
        return new ParsedIdentity(name, List.copyOf(props));
    }

    // The letters allowed in each part, as Minecraft has them. For values also '+', '.' and '-', which a mod may use in
    // numbers. None may have '[', ']', ',', '=' or a space.
    private static final boolean[] NAMESPACE_CHARS = charset("abcdefghijklmnopqrstuvwxyz0123456789_.-");
    private static final boolean[] PATH_CHARS = charset("abcdefghijklmnopqrstuvwxyz0123456789_./-");
    private static final boolean[] PROP_NAME_CHARS = charset("abcdefghijklmnopqrstuvwxyz0123456789_");
    private static final boolean[] PROP_VALUE_CHARS = charset("abcdefghijklmnopqrstuvwxyz0123456789_.+-");

    private static boolean[] charset(String allowed) {
        var table = new boolean[128];
        for (int i = 0; i < allowed.length(); i++) {
            table[allowed.charAt(i)] = true;
        }
        return table;
    }

    private static void checkCharset(String s, int from, int to, boolean[] allowed,
                                     String what, String identity) {
        if (from >= to) {
            throw new IllegalArgumentException("empty " + what + " in: " + identity);
        }
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c >= 128 || !allowed[c]) {
                throw new IllegalArgumentException("illegal character '" + c + "' in "
                        + what + " of: " + identity);
            }
        }
    }
}

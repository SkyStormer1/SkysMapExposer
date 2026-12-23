// From LOD Server Support (https://github.com/VoX/lod-server-support), Copyright (c) 2026 VoX, MIT License.
// Only the package and the comments were changed. See THIRD-PARTY-NOTICES.
package com.skystormer.skysmapexposer.serverdata.lss;

/**
 * What was received can't be right: it is cut off, a number in it is too big or negative, or it breaks a rule of
 * the layout. Whatever a server sends, reading it ends in this and in no other error, and never uses up the
 * memory.
 */
public final class WireFormatException extends RuntimeException {
    public WireFormatException(String message) {
        super(message);
    }
}

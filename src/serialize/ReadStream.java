package serialize;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Stream class for reading bitpacked data: a wrapper around
 * {@link BitReader} presenting the unified {@link BitStream} interface.
 *
 * The read side faces untrusted data: every refusal rule of STANDARD.md
 * binds here in every build mode. Out-of-range or truncated wire data
 * returns false; hostile bytes never throw. That no-trap guarantee covers
 * the wire and the value/declaration bounds. Passing a null reference
 * holder (an {@link IntRef}, a {@link Ref}, and the other holder types) or
 * a null {@link Serializer} object is the caller's misuse outside the
 * guarantee and throws {@link NullPointerException}.
 *
 * A refused read leaves its scalar destination unwritten — the holder cell
 * holds what it held before the call — except for a caller-owned buffer,
 * whose contents are unspecified after a refusal.
 *
 * A failed read is terminal: nothing after the failing operation has a
 * defined position, so the stream latches. Every read after the first
 * refusal returns false, consuming no bits and writing no destination, until
 * {@link #reset} points the stream at data again. {@link #getRefusal} names
 * the FIRST refusal's reason; the later refusals are its echoes.
 *
 * A reader of a packet reads {@link #serializeEnd} after the last field of
 * the packet's top-level object, with the stream holding exactly the bytes
 * the writer reported: without it, trailing bytes and padding go unexamined.
 */
public final class ReadStream implements BitStream
{
    private final BitReader reader;

    /**
     * The failure latch. The first refused read sets it, every later read on
     * this stream refuses without consuming a bit or writing a destination,
     * and only {@link #reset} clears it.
     */
    private boolean failed;

    /** The first refusal's reason, NONE until a read refuses. Set with the latch, cleared only by {@link #reset}. */
    private Refusal refusal = Refusal.NONE;

    /**
     * Decodes a string payload the validator accepted. REPORT, never
     * REPLACE: a malformed payload must be refused, and a decoder that
     * substitutes U+FFFD would hand back text the wire never carried.
     */
    private final CharsetDecoder utf8Decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput( CodingErrorAction.REPORT )
        .onUnmappableCharacter( CodingErrorAction.REPORT );

    /** The string length cell, reused across reads: the type has a Ref-typed length argument. */
    private final IntRef stringLength = new IntRef();

    /** The string payload scratch, grown on demand and reused across reads. */
    private byte[] stringScratch = EMPTY;

    /**
     * @param buffer the buffer to read from. Any array size works; at least
     *        8 bytes of slack past {@code bytes} is fastest. See {@link BitReader}.
     * @param bytes the number of bytes of packet data to read. A null array,
     *        or a count that is negative or past the array, is the caller's
     *        misuse: the stream refuses it as value_out_of_range here, and
     *        every read refuses after it (IMPLEMENTING.md U7).
     */
    public ReadStream( byte[] buffer, int bytes )
    {
        reader = new BitReader( EMPTY, 0 );
        reset( buffer, bytes );
    }

    private static final byte[] EMPTY = new byte[0];

    /**
     * Rewinds the stream over the given buffer, the allocation-free reuse
     * surface: same contract as the constructor.
     * @param buffer the buffer to read from. Any array size works; at least
     *        8 bytes of slack past {@code bytes} is fastest. See {@link BitReader}.
     * @param bytes the number of bytes of packet data to read. Misuse is
     *        refused as for the constructor.
     */
    public void reset( byte[] buffer, int bytes )
    {
        failed = false;
        refusal = Refusal.NONE;
        // IMPLEMENTING.md U7: a byte count outside the array is the caller's
        // misuse on read, refused as value_out_of_range at initialization
        // rather than thrown, and every read on the stream refuses after it
        if ( buffer == null || bytes < 0 || bytes > buffer.length )
        {
            reader.reset( EMPTY, 0 );
            fail( Refusal.VALUE_OUT_OF_RANGE );
            return;
        }
        reader.reset( buffer, bytes );
    }

    @Override public boolean isWriting() { return false; }

    @Override public boolean isReading() { return true; }

    /** Has a read on this stream failed? Every read after the first refusal refuses. */
    public boolean isFailed()
    {
        return failed;
    }

    /**
     * Why did this stream refuse? The reason for the first refused read since
     * the stream was created or reset, or {@link Refusal#NONE} if nothing has
     * been refused.
     */
    public Refusal getRefusal()
    {
        return refusal;
    }

    /**
     * Fails the stream with a reason, through the same latch every refusal
     * takes, so a refusal reads as {@code return stream.fail( reason );}. The
     * FIRST reason is kept: a refusal on a stream that has already failed is
     * an echo. IMPLEMENTING.md U14: {@code null} or {@link Refusal#NONE}
     * records {@link Refusal#REJECTED}, never none, because a refused stream
     * that reported none would be relabelled by the next read. Always false.
     */
    @Override
    public boolean fail( Refusal reason )
    {
        if ( !failed )
        {
            failed = true;
            refusal = ( reason == null || reason == Refusal.NONE ) ? Refusal.REJECTED : reason;
        }
        return false;
    }

    // the contracts of the hot operations live in their own methods so the
    // hot bodies stay small enough for the JIT to inline: an assert's
    // bytecode is carried even when -ea is absent, and it counts against
    // inlining thresholds

    // IMPLEMENTING.md U7 and U16: a caller declaration that cannot be right
    // (a bit count outside its range, min above max) refuses as
    // value_out_of_range before any bits move, in every build. A bit count
    // in [1,n] is one unsigned compare: bits - 1 below n.

    @Override
    public boolean serializeBits( IntRef value, int bits )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        if ( Integer.compareUnsigned( bits - 1, 32 ) >= 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        if ( reader.wouldReadPastEnd( bits ) )
        {
            return fail( Refusal.PAST_END );
        }
        value.value = reader.readBits( bits );
        return true;
    }

    @Override
    public boolean serializeBits64( LongRef value, int bits )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        if ( Integer.compareUnsigned( bits - 1, 64 ) >= 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        if ( bits <= 32 )
        {
            if ( reader.wouldReadPastEnd( bits ) )
            {
                return fail( Refusal.PAST_END );
            }
            value.value = Integer.toUnsignedLong( reader.readBits( bits ) );
        }
        else
        {
            // low dword first, then the high remainder — each group checked on its own,
            // matching the reference macro's composition from two 32-bit operations
            if ( reader.wouldReadPastEnd( 32 ) )
            {
                return fail( Refusal.PAST_END );
            }
            long lo = Integer.toUnsignedLong( reader.readBits( 32 ) );
            if ( reader.wouldReadPastEnd( bits - 32 ) )
            {
                return fail( Refusal.PAST_END );
            }
            long hi = Integer.toUnsignedLong( reader.readBits( bits - 32 ) );
            value.value = ( hi << 32 ) | lo;
        }
        return true;
    }

    @Override
    public boolean serializeInt( IntRef value, int min, int max )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        if ( min > max )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        int bits = SerializeUtil.bitsRequired( min, max );
        if ( bits == 0 )
        {
            value.value = min;              // degenerate range: the value IS the range
            return true;
        }
        if ( reader.wouldReadPastEnd( bits ) )
        {
            return fail( Refusal.PAST_END );
        }
        int unsignedValue = reader.readBits( bits );
        if ( Integer.compareUnsigned( unsignedValue, max - min ) > 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        // add in the unsigned domain: wraps when the range is wider than 2^31
        value.value = unsignedValue + min;
        return true;
    }

    @Override
    public boolean serializeInt64( LongRef value, long min, long max )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        if ( min > max )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        int bits = SerializeUtil.bitsRequired64( min, max );
        if ( bits == 0 )
        {
            value.value = min;              // degenerate range: the value IS the range
            return true;
        }
        // one truncation check for the whole value, matching the reference stream method
        if ( reader.wouldReadPastEnd( bits ) )
        {
            return fail( Refusal.PAST_END );
        }
        long unsignedValue;
        if ( bits <= 32 )
        {
            unsignedValue = Integer.toUnsignedLong( reader.readBits( bits ) );
        }
        else
        {
            long lo = Integer.toUnsignedLong( reader.readBits( 32 ) );
            long hi = Integer.toUnsignedLong( reader.readBits( bits - 32 ) );
            unsignedValue = ( hi << 32 ) | lo;
        }
        if ( Long.compareUnsigned( unsignedValue, max - min ) > 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        // add in the unsigned domain: wraps when the range is wider than 2^63
        value.value = unsignedValue + min;
        return true;
    }

    @Override
    public boolean serializeInt128( Ref<Int128Value> value, Int128Value min, Int128Value max )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        if ( min.compareTo( max ) > 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        UInt128Value unsignedMin = min.toUnsigned();
        UInt128Value unsignedMax = max.toUnsigned();
        int bits = SerializeUtil.bitsRequired128( unsignedMin, unsignedMax );
        if ( bits == 0 )
        {
            value.value = min;              // degenerate range: the value IS the range
            return true;
        }
        // one truncation check for the whole value, matching the reference stream method
        if ( reader.wouldReadPastEnd( bits ) )
        {
            return fail( Refusal.PAST_END );
        }
        UInt128Value offset = readGroups128( bits );
        if ( offset.compareUnsigned( unsignedMax.subtract( unsignedMin ) ) > 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        // add in the unsigned domain: wraps when the range is wider than 2^127
        value.value = Int128Value.fromUnsigned( offset.add( unsignedMin ) );
        return true;
    }

    // 32-bit groups, least significant first, for a width of 1 to 128 bits.
    // The caller has already priced the whole value against the stream end and
    // has routed the zero-bit degenerate range away: the bit primitive reads
    // 1 to 32 bits per group.
    private UInt128Value readGroups128( int bits )
    {
        long group0 = 0;
        long group1 = 0;
        long group2 = 0;
        long group3 = 0;
        if ( bits <= 32 )
        {
            group0 = Integer.toUnsignedLong( reader.readBits( bits ) );
        }
        else if ( bits <= 64 )
        {
            group0 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            group1 = Integer.toUnsignedLong( reader.readBits( bits - 32 ) );
        }
        else if ( bits <= 96 )
        {
            group0 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            group1 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            group2 = Integer.toUnsignedLong( reader.readBits( bits - 64 ) );
        }
        else
        {
            group0 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            group1 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            group2 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            group3 = Integer.toUnsignedLong( reader.readBits( bits - 96 ) );
        }
        return new UInt128Value( ( group3 << 32 ) | group2, ( group1 << 32 ) | group0 );
    }

    @Override
    public boolean serializeUint8( IntRef value )
    {
        return serializeBits( value, 8 );
    }

    @Override
    public boolean serializeUint16( IntRef value )
    {
        return serializeBits( value, 16 );
    }

    @Override
    public boolean serializeUint32( IntRef value )
    {
        return serializeBits( value, 32 );
    }

    @Override
    public boolean serializeUint64( LongRef value )
    {
        return serializeBits64( value, 64 );
    }

    @Override
    public boolean serializeUint128( Ref<UInt128Value> value )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // the low 64-bit half first, then the high half — composed from 32-bit
        // groups with per-group truncation checks, matching the reference macro
        if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
        long a = Integer.toUnsignedLong( reader.readBits( 32 ) );
        if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
        long b = Integer.toUnsignedLong( reader.readBits( 32 ) );
        if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
        long c = Integer.toUnsignedLong( reader.readBits( 32 ) );
        if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
        long d = Integer.toUnsignedLong( reader.readBits( 32 ) );
        value.value = new UInt128Value( ( d << 32 ) | c, ( b << 32 ) | a );
        return true;
    }

    @Override
    public boolean serializeBool( BoolRef value )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        if ( reader.wouldReadPastEnd( 1 ) )
        {
            return fail( Refusal.PAST_END );
        }
        value.value = reader.readBits( 1 ) != 0;
        return true;
    }

    @Override
    public boolean serializeFloat( FloatRef value )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        if ( reader.wouldReadPastEnd( 32 ) )
        {
            return fail( Refusal.PAST_END );
        }
        // STANDARD.md, "Finite values only": the test runs on the RAW BITS,
        // before any conversion, and refuses NaN with any payload or sign and
        // both infinities before the destination is written. Every finite
        // pattern, -0 and the subnormals included, comes back bit exact.
        int bits = reader.readBits( 32 );
        if ( !SerializeUtil.floatBitsAreFinite( bits ) )
        {
            return fail( Refusal.NON_FINITE_FLOAT );
        }
        value.value = Float.intBitsToFloat( bits );
        return true;
    }

    @Override
    public boolean serializeDouble( DoubleRef value )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // two 32-bit groups with per-group truncation checks, matching the
        // reference macro's composition
        if ( reader.wouldReadPastEnd( 32 ) )
        {
            return fail( Refusal.PAST_END );
        }
        long lo = Integer.toUnsignedLong( reader.readBits( 32 ) );
        if ( reader.wouldReadPastEnd( 32 ) )
        {
            return fail( Refusal.PAST_END );
        }
        long hi = Integer.toUnsignedLong( reader.readBits( 32 ) );
        long bits = ( hi << 32 ) | lo;
        // the finite rule at this width, on the raw bits, before the destination is written
        if ( !SerializeUtil.doubleBitsAreFinite( bits ) )
        {
            return fail( Refusal.NON_FINITE_FLOAT );
        }
        value.value = Double.longBitsToDouble( bits );
        return true;
    }

    @Override
    public boolean serializeCompressedFloat( FloatRef value, float min, float max, float resolution )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // U16: a declaration the params derivation would assert on is the
        // caller's misuse, refused before any bits move
        if ( !SerializeUtil.compressedFloatDeclarationIsValid( min, max, resolution ) )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        long maxIntegerValue = SerializeUtil.compressedFloatMaxIntegerValue( min, max, resolution );
        return serializeCompressedFloatPrecomputed( value, maxIntegerValue,
                                                    SerializeUtil.bitsRequired( 0, (int) maxIntegerValue ), max - min, min );
    }

    @Override
    public boolean serializeCompressedFloatPrecomputed( FloatRef value, long maxIntegerValue, int bits, float delta, float min )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // U16: constants that cannot be what the params derive refuse, before any bits move
        if ( !SerializeUtil.compressedFloatConstantsAreConsistent( maxIntegerValue, bits, delta ) )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        if ( reader.wouldReadPastEnd( bits ) )
        {
            return fail( Refusal.PAST_END );
        }
        int integerValue = reader.readBits( bits );
        // reject an integer above maxIntegerValue smuggled into the bit headroom
        if ( Integer.toUnsignedLong( integerValue ) > maxIntegerValue )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        // STANDARD.md, "The decode must be finite": every operand is finite and
        // the integer is in range, and still the final add can round past
        // FLT_MAX — [3 * 2^103, FLT_MAX] at resolution 2^104 decodes its top
        // integer to +inf. Refused, never handed back.
        float decoded = SerializeUtil.compressedFloatReadValue( integerValue, maxIntegerValue, delta, min );
        if ( !SerializeUtil.floatBitsAreFinite( Float.floatToRawIntBits( decoded ) ) )
        {
            return fail( Refusal.NON_FINITE_FLOAT );
        }
        value.value = decoded;
        return true;
    }

    @Override
    public boolean serializeBytes( byte[] data, int bytes )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // U7 and U16: a negative count, or a destination without the capacity
        // for it, is the caller's misuse, refused before any bits move. A null
        // destination is a valid no-op only when the count is zero, matching
        // the reference's acceptance of (nullptr, 0).
        if ( bytes < 0 || ( data == null ? bytes != 0 : bytes > data.length ) )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        // the align first, so set padding is refused as nonzero_padding even
        // when the payload would also run past the end
        if ( !serializeAlign() )
        {
            return false;                   // the align latched its own reason
        }
        // compare in bytes rather than bits, consistent with the reference's bookkeeping
        if ( bytes > reader.getBitsRemaining() / 8 )
        {
            return fail( Refusal.PAST_END );
        }
        reader.readBytes( data, bytes );
        return true;
    }

    @Override
    public boolean serializeAlign()
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        int alignBits = reader.getAlignBits();
        if ( reader.wouldReadPastEnd( alignBits ) )
        {
            return fail( Refusal.PAST_END );
        }
        if ( !reader.readAlign() )
        {
            return fail( Refusal.NONZERO_PADDING );     // the padding was not zero
        }
        return true;
    }

    @Override
    public boolean serializeString( Ref<String> value, int bufferSize )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // U7: a buffer below 1 has no room for even the empty string's
        // terminator, and a length range of [0, bufferSize - 1] below zero
        // would let the wire choose a negative length. Refused before any bits move
        if ( bufferSize < 1 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        // the length, over [0, bufferSize-1]
        IntRef length = stringLength;
        if ( !serializeInt( length, 0, bufferSize - 1 ) )
        {
            return false;                   // the length latched its own reason
        }
        // the bytes, which align: the align first, so set padding is refused as
        // nonzero_padding even when the payload would also run past the end,
        // then the length is priced against the stream BEFORE the payload
        // buffer is grown, so a short hostile stream cannot force an
        // allocation of up to bufferSize bytes
        if ( !serializeAlign() )
        {
            return false;                   // the align latched its own reason
        }
        if ( length.value > reader.getBitsRemaining() / 8 )
        {
            return fail( Refusal.PAST_END );
        }
        if ( stringScratch.length < length.value )
        {
            stringScratch = new byte[length.value];
        }
        byte[] utf8 = stringScratch;
        if ( !serializeBytes( utf8, length.value ) )
        {
            return false;                   // the bytes latched their own reason
        }
        // STANDARD.md, "string". Embedded NUL first, over the WHOLE payload: a
        // zero byte among the transmitted bytes gives the payload two lengths,
        // and everything between them rides invisibly. NUL is valid UTF-8, so
        // the validator below cannot catch it, and a payload that breaks both
        // rules is embedded_nul.
        for ( int i = 0; i < length.value; i++ )
        {
            if ( utf8[i] == 0 )
            {
                return fail( Refusal.EMBEDDED_NUL );
            }
        }
        if ( !SerializeUtil.isValidUtf8( utf8, length.value ) )
        {
            return fail( Refusal.INVALID_UTF8 );
        }
        // a strict decode of what the validator accepted: no replacement, no
        // normalization, no stripped byte order mark, so the string round trips
        // to exactly the bytes read
        String decoded;
        try
        {
            decoded = utf8Decoder.reset().decode( ByteBuffer.wrap( utf8, 0, length.value ) ).toString();
        }
        catch ( CharacterCodingException error )
        {
            return fail( Refusal.INVALID_UTF8 );
        }
        value.value = decoded;
        return true;
    }

    @Override
    public boolean serializeIntRelative( int previous, IntRef current )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // the domain: previous is caller state, never off the wire. Outside it
        // is the caller's misuse, refused before any bits move (U16)
        if ( previous < 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }

        // the one-bit tier
        if ( reader.wouldReadPastEnd( 1 ) )
        {
            return fail( Refusal.PAST_END );
        }
        if ( reader.readBits( 1 ) != 0 )
        {
            return acceptIntRelative( previous, (long) previous + 1, current );
        }

        // the bounded difference tiers
        for ( int tier = 0; tier < RELATIVE_TIER_MIN.length; tier++ )
        {
            if ( reader.wouldReadPastEnd( 1 ) )
            {
                return fail( Refusal.PAST_END );
            }
            if ( reader.readBits( 1 ) != 0 )
            {
                int tierMin = RELATIVE_TIER_MIN[tier];
                int tierMax = RELATIVE_TIER_MAX[tier];
                int bits = SerializeUtil.bitsRequired( tierMin, tierMax );
                if ( reader.wouldReadPastEnd( bits ) )
                {
                    return fail( Refusal.PAST_END );
                }
                // every pattern of the payload is a difference in the tier's range, so
                // none is refused for its own value; only the reconstruction is judged
                int unsignedValue = reader.readBits( bits );
                long difference = Integer.toUnsignedLong( unsignedValue ) + tierMin;
                return acceptIntRelative( previous, previous + difference, current );
            }
        }

        // the final tier transmits current, not the difference. Its 32 raw bits
        // are unsigned, so a value with the top bit set lies outside the domain
        // and the reconstruction check refuses it.
        if ( reader.wouldReadPastEnd( 32 ) )
        {
            return fail( Refusal.PAST_END );
        }
        long absolute = Integer.toUnsignedLong( reader.readBits( 32 ) );
        // STANDARD.md, "The absolute tier is canonical too". The domain and
        // ordering rule comes first, so a current outside the domain is
        // value_out_of_range whatever its difference; then a difference a
        // bounded tier carries is a second encoding of its value. Both in a
        // long, which cannot wrap.
        if ( absolute <= Integer.MAX_VALUE && absolute > previous && absolute - previous <= 69909 )
        {
            return fail( Refusal.NON_CANONICAL );
        }
        return acceptIntRelative( previous, absolute, current );
    }

    // STANDARD.md, "int_relative": every tier reconstructs current in a width
    // that cannot wrap — a long here — and the read is refused unless the
    // result lies in the domain, 0 to 2^31 - 1 inclusive, and is strictly
    // greater than previous. The destination is written only on acceptance.
    private boolean acceptIntRelative( int previous, long reconstructed, IntRef current )
    {
        if ( reconstructed < 0 || reconstructed > Integer.MAX_VALUE )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        if ( reconstructed <= previous )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        current.value = (int) reconstructed;
        return true;
    }

    // STANDARD.md, "int_relative": each bounded tier holds exactly a power of two
    // values, so its payload is as wide as it needs to be
    static final int[] RELATIVE_TIER_MIN = { 2, 6, 22, 278, 4374 };
    static final int[] RELATIVE_TIER_MAX = { 5, 21, 277, 4373, 69909 };

    @Override
    public boolean serializeFixed( LongRef value, int integerBits, int fractionBits, long minUnits, long maxUnits )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // U16: a fixed point declaration that does not fit its Q format refuses
        if ( !SerializeUtil.fixedDeclarationIsValid( integerBits, fractionBits, false, minUnits, maxUnits ) )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }

        long rawMin = minUnits << fractionBits;
        long rawMax = maxUnits << fractionBits;
        long rawRange = rawMax - rawMin;

        if ( minUnits == maxUnits )
        {
            value.value = rawMin;               // degenerate range: the value IS the range
            return true;
        }

        int bits = SerializeUtil.bitsRequired64( rawMin, rawMax );

        long offset;
        if ( bits <= 32 )
        {
            if ( reader.wouldReadPastEnd( bits ) )
            {
                return fail( Refusal.PAST_END );
            }
            offset = Integer.toUnsignedLong( reader.readBits( bits ) );
        }
        else
        {
            // per-group truncation checks: the reference composes this path from
            // two stream-level 32-bit operations
            if ( reader.wouldReadPastEnd( 32 ) )
            {
                return fail( Refusal.PAST_END );
            }
            long lo = Integer.toUnsignedLong( reader.readBits( 32 ) );
            if ( reader.wouldReadPastEnd( bits - 32 ) )
            {
                return fail( Refusal.PAST_END );
            }
            long hi = Integer.toUnsignedLong( reader.readBits( bits - 32 ) );
            offset = ( hi << 32 ) | lo;
        }

        // reject raw values outside [rawMin,rawMax] smuggled into the bit headroom — reject, never clamp
        if ( Long.compareUnsigned( offset, rawRange ) > 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        value.value = rawMin + offset;
        return true;
    }

    @Override
    public boolean serializeFixed128( Ref<Int128Value> value, int integerBits, int fractionBits, long minUnits, long maxUnits )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        // U16: a fixed point declaration that does not fit its Q format refuses
        if ( !SerializeUtil.fixedDeclarationIsValid( integerBits, fractionBits, true, minUnits, maxUnits ) )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }

        UInt128Value rawMin = Int128Value.fromLong( minUnits ).toUnsigned().shiftLeft( fractionBits );
        UInt128Value rawMax = Int128Value.fromLong( maxUnits ).toUnsigned().shiftLeft( fractionBits );
        UInt128Value rawRange = rawMax.subtract( rawMin );

        if ( minUnits == maxUnits )
        {
            // degenerate range: zero bits on every storage width (STANDARD.md)
            value.value = Int128Value.fromUnsigned( rawMin );
            return true;
        }

        int bits = SerializeUtil.bitsRequired64( minUnits, maxUnits ) + fractionBits;

        // per-group truncation checks: the reference composes the wide path from
        // stream-level 32-bit operations
        long group0 = 0;
        long group1 = 0;
        long group2 = 0;
        long group3 = 0;
        if ( bits <= 32 )
        {
            if ( reader.wouldReadPastEnd( bits ) ) return fail( Refusal.PAST_END );
            group0 = Integer.toUnsignedLong( reader.readBits( bits ) );
        }
        else if ( bits <= 64 )
        {
            if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
            group0 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            if ( reader.wouldReadPastEnd( bits - 32 ) ) return fail( Refusal.PAST_END );
            group1 = Integer.toUnsignedLong( reader.readBits( bits - 32 ) );
        }
        else if ( bits <= 96 )
        {
            if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
            group0 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
            group1 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            if ( reader.wouldReadPastEnd( bits - 64 ) ) return fail( Refusal.PAST_END );
            group2 = Integer.toUnsignedLong( reader.readBits( bits - 64 ) );
        }
        else
        {
            if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
            group0 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
            group1 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            if ( reader.wouldReadPastEnd( 32 ) ) return fail( Refusal.PAST_END );
            group2 = Integer.toUnsignedLong( reader.readBits( 32 ) );
            if ( reader.wouldReadPastEnd( bits - 96 ) ) return fail( Refusal.PAST_END );
            group3 = Integer.toUnsignedLong( reader.readBits( bits - 96 ) );
        }
        UInt128Value offset = new UInt128Value( ( group3 << 32 ) | group2, ( group1 << 32 ) | group0 );

        // reject raw values outside [rawMin,rawMax] smuggled into the bit headroom — reject, never clamp
        if ( offset.compareUnsigned( rawRange ) > 0 )
        {
            return fail( Refusal.VALUE_OUT_OF_RANGE );
        }
        value.value = Int128Value.fromUnsigned( rawMin.add( offset ) );
        return true;
    }

    @Override
    public boolean serializeObject( Serializer object )
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        if ( !object.serialize( this ) )
        {
            // the object's own serialize refused: the caller's refusal, latched as
            // rejected unless a read inside it already refused (the first reason wins)
            return fail( Refusal.REJECTED );
        }
        // a callback that swallowed an inner refusal and returned true still refuses
        return !failed;
    }

    /**
     * STANDARD.md, "Refusal reasons": the caller refuses a value whose bytes
     * were well formed. Latches {@link Refusal#REJECTED} unless the stream
     * already refused, in which case the first reason stands. Always false.
     */
    @Override
    public boolean reject()
    {
        return fail( Refusal.REJECTED );
    }

    /**
     * STANDARD.md, "end": the object ends at the bit index after its last
     * field, and the stream must end there too. Consults the failure state
     * first, like every read; then refuses a whole byte or more left over as
     * trailing_data, which is checked before the padding; then reads the
     * final byte's remaining 0 to 7 bits and refuses any set one as
     * nonzero_padding. An accepted end leaves the stream exactly consumed.
     */
    @Override
    public boolean serializeEnd()
    {
        if ( failed ) return false;         // the latch: a failed stream refuses everything after
        long remaining = reader.getBitsRemaining();
        if ( remaining >= 8 )
        {
            return fail( Refusal.TRAILING_DATA );
        }
        // fewer than 8 bits remain here, so this is all of them: the final byte's padding
        int paddingBits = (int) ( remaining % 8 );
        if ( paddingBits > 0 )
        {
            int padding = reader.readBits( paddingBits );
            if ( padding != 0 )
            {
                return fail( Refusal.NONZERO_PADDING );
            }
        }
        return true;
    }

    @Override
    public int getAlignBits()
    {
        return reader.getAlignBits();
    }

    @Override
    public long getBitsProcessed()
    {
        return reader.getBitsRead();
    }

    @Override
    public long getBytesProcessed()
    {
        return ( reader.getBitsRead() + 7 ) / 8;
    }
}

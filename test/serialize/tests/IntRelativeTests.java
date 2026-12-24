package serialize.tests;

import serialize.*;

import static serialize.tests.Harness.check;
import static serialize.tests.Harness.checkEqual;
import static serialize.tests.Harness.test;

/** The relative-integer ladder: every tier boundary, the fallback, and its refusals. */
final class IntRelativeTests
{
    private IntRelativeTests() {}

    static void run()
    {
        test( "intRelative: every tier boundary round trips at its pinned bit cost", () -> {
            // { difference, expected bits on the wire }
            int[][] cases = {
                { 1, 1 },                   // the one-bit tier
                { 2, 2 + 2 },               // 2–5: two flags + 2 bits
                { 5, 2 + 2 },
                { 6, 3 + 4 },               // 6–21: three flags + 4 bits
                { 21, 3 + 4 },
                { 22, 4 + 8 },              // 22–277: four flags + 8 bits
                { 277, 4 + 8 },
                { 278, 5 + 12 },            // 278–4373: five flags + 12 bits
                { 2000, 5 + 12 },           // the golden battery's twelve-bit bucket
                { 4373, 5 + 12 },
                { 4374, 6 + 16 },           // 4374–69909: six flags + 16 bits
                { 69909, 6 + 16 },
                { 69910, 6 + 32 },          // the fallback: six flags + current as raw 32
                { 100000, 6 + 32 },
            };
            for ( int[] c : cases )
            {
                int previous = 100;
                int current = previous + c[0];

                byte[] buffer = new byte[16];
                WriteStream writer = new WriteStream( buffer, 8 );
                check( writer.serializeIntRelative( previous, new IntRef( current ) ) );
                checkEqual( writer.getBitsProcessed(), c[1], "bit cost of difference " + c[0] );
                writer.flush();

                MeasureStream measure = new MeasureStream();
                check( measure.serializeIntRelative( previous, new IntRef( current ) ) );
                checkEqual( measure.getBitsProcessed(), c[1], "measure agrees for difference " + c[0] );

                ReadStream reader = new ReadStream( buffer, (int) writer.getBytesProcessed() );
                IntRef readBack = new IntRef();
                check( reader.serializeIntRelative( previous, readBack ) );
                checkEqual( readBack.value, current, "round trip difference " + c[0] );
            }
        } );

        test( "intRelative: the fallback rejects current <= previous", () -> {
            byte[] buffer = new byte[8 + 8];
            WriteStream writer = new WriteStream( buffer, 8 );
            check( writer.serializeBits( new IntRef( 0 ), 6 ) );            // six false flags
            check( writer.serializeBits( new IntRef( 50 ), 32 ) );          // current = 50 against previous = 100
            writer.flush();

            ReadStream reader = new ReadStream( buffer, 8 );
            IntRef current = new IntRef();
            check( !reader.serializeIntRelative( 100, current ), "50 after 100 refused" );
            check( reader.getRefusal() == Refusal.VALUE_OUT_OF_RANGE, "as value_out_of_range" );
        } );

        test( "intRelative: the whole domain travels, from zero to the top", () -> {
            // { previous, current } — the widest gap the domain allows, and its top edge
            int[][] cases = {
                { 0, Integer.MAX_VALUE },                                   // the absolute tier, end to end
                { Integer.MAX_VALUE - 1, Integer.MAX_VALUE },               // the one-bit tier at the top
                { Integer.MAX_VALUE - 6, Integer.MAX_VALUE },               // a bounded tier at the top
            };
            for ( int[] c : cases )
            {
                byte[] buffer = new byte[8 + 8];
                WriteStream writer = new WriteStream( buffer, 8 );
                check( writer.serializeIntRelative( c[0], new IntRef( c[1] ) ) );
                writer.flush();

                MeasureStream measure = new MeasureStream();
                check( measure.serializeIntRelative( c[0], new IntRef( c[1] ) ) );
                checkEqual( measure.getBitsProcessed(), writer.getBitsProcessed(), "measure agrees" );

                ReadStream reader = new ReadStream( buffer, (int) writer.getBytesProcessed() );
                IntRef current = new IntRef();
                check( reader.serializeIntRelative( c[0], current ) );
                checkEqual( current.value, c[1], "round trip " + c[0] + " -> " + c[1] );
            }
        } );

        test( "intRelative: a reconstruction past the domain is refused in every tier", () -> {
            // the same bytes decode one step lower: the refusal is on the
            // reconstructed value, not on the byte pattern
            int[] differences = { 1, 5, 20, 200, 3000, 50000 };
            for ( int difference : differences )
            {
                byte[] buffer = new byte[8 + 8];
                WriteStream writer = new WriteStream( buffer, 8 );
                check( writer.serializeIntRelative( 10, new IntRef( 10 + difference ) ) );
                writer.flush();
                int bytes = (int) writer.getBytesProcessed();

                int overflowing = Integer.MAX_VALUE - difference + 1;       // reconstructs one past the domain
                ReadStream reader = new ReadStream( buffer, bytes );
                IntRef current = new IntRef( 0x5E5E5E5E );
                check( !reader.serializeIntRelative( overflowing, current ), "difference " + difference + " past the domain refused" );
                checkEqual( current.value, 0x5E5E5E5E, "the refusal wrote nothing" );

                ReadStream inside = new ReadStream( buffer, bytes );
                IntRef accepted = new IntRef();
                check( inside.serializeIntRelative( overflowing - 1, accepted ), "difference " + difference + " one step inside accepted" );
                checkEqual( accepted.value, Integer.MAX_VALUE, "the twin decodes to the domain top" );
            }
        } );

        test( "intRelative: the absolute tier reads its 32 raw bits unsigned", () -> {
            // a top-bit-set absolute value is outside the domain, whatever previous is
            byte[] buffer = new byte[8 + 8];
            WriteStream writer = new WriteStream( buffer, 8 );
            check( writer.serializeBits( new IntRef( 0 ), 6 ) );            // six false flags
            check( writer.serializeBits( new IntRef( 0x80000000 ), 32 ) );  // 2^31, one past the domain
            writer.flush();

            ReadStream reader = new ReadStream( buffer, (int) writer.getBytesProcessed() );
            IntRef current = new IntRef( 0x5E5E5E5E );
            check( !reader.serializeIntRelative( 100, current ), "top bit set refused" );
            checkEqual( current.value, 0x5E5E5E5E, "the refusal wrote nothing" );
        } );

        test( "intRelative: the absolute tier is canonical — a bounded difference there is non_canonical", () -> {
            // { previous, current carried in the absolute tier, the reason a reader must give, or null to accept }
            Object[][] cases = {
                { 100, 101L, Refusal.NON_CANONICAL },                       // a difference of one: the one-bit tier's
                { 100, 100L + 69909, Refusal.NON_CANONICAL },               // the last bounded difference
                { 100, 100L + 69910, null },                                // the first absolute difference
                { 0, (long) Integer.MAX_VALUE, null },                      // the domain, end to end
                // the domain and ordering rule comes first: past the domain is
                // value_out_of_range whatever the difference, which a reader that
                // subtracts in 32 bits or tests the difference first gets wrong
                { Integer.MAX_VALUE - 1, 0x80000000L, Refusal.VALUE_OUT_OF_RANGE },
                { 100, 100L, Refusal.VALUE_OUT_OF_RANGE },                  // not increasing
            };
            for ( Object[] c : cases )
            {
                int previous = (Integer) c[0];
                long absolute = (Long) c[1];
                Refusal reason = (Refusal) c[2];

                byte[] buffer = new byte[8 + 8];
                WriteStream writer = new WriteStream( buffer, 8 );
                check( writer.serializeBits( new IntRef( 0 ), 6 ) );            // six false flags: the absolute tier
                check( writer.serializeBits( new IntRef( (int) absolute ), 32 ) );
                writer.flush();

                ReadStream reader = new ReadStream( buffer, (int) writer.getBytesProcessed() );
                IntRef current = new IntRef( 0x5E5E5E5E );
                boolean ok = reader.serializeIntRelative( previous, current );
                String what = previous + " -> " + absolute;
                if ( reason == null )
                {
                    check( ok, what + " accepted" );
                    checkEqual( current.value, absolute, what + " decodes" );
                }
                else
                {
                    check( !ok, what + " refused" );
                    check( reader.getRefusal() == reason, what + " refused as " + reason + ", not " + reader.getRefusal() );
                    checkEqual( current.value, 0x5E5E5E5E, what + ": the refusal wrote nothing" );
                }
            }
        } );

        test( "intRelative: every difference to the first absolute one costs exactly its tier's width", () -> {
            // STANDARD.md, "int_relative": each bounded tier holds exactly a power of two values, so its
            // payload wastes no bit. One value too many in any tier costs that tier a bit (format 2.0 did,
            // in all five), and one too few moves its neighbour, so either goes red here.
            // { the tier's last difference, its bits on the wire }
            int[][] tiers = { { 1, 1 }, { 5, 4 }, { 21, 7 }, { 277, 12 }, { 4373, 17 }, { 69909, 22 }, { 69910, 38 } };
            int previous = 1000;
            int tier = 0;
            for ( int difference = 1; difference <= 69910; difference++ )
            {
                if ( difference > tiers[tier][0] )
                {
                    tier++;
                }
                int bits = tiers[tier][1];
                int current = previous + difference;

                byte[] buffer = new byte[16];
                WriteStream writer = new WriteStream( buffer, 8 );
                check( writer.serializeIntRelative( previous, new IntRef( current ) ) );
                writer.flush();
                checkEqual( writer.getBitsProcessed(), bits, "bits written for difference " + difference );

                MeasureStream measure = new MeasureStream();
                check( measure.serializeIntRelative( previous, new IntRef( current ) ) );
                checkEqual( measure.getBitsProcessed(), bits, "bits measured for difference " + difference );

                ReadStream reader = new ReadStream( buffer, (int) writer.getBytesProcessed() );
                IntRef readBack = new IntRef();
                check( reader.serializeIntRelative( previous, readBack ), "difference " + difference + " reads" );
                checkEqual( readBack.value, current, "round trip difference " + difference );
                check( reader.serializeEnd(), "the end after difference " + difference );
            }
            checkEqual( tier, 6, "every tier was reached" );
        } );

        test( "intRelative: a tier's payload with every bit set is its last difference", () -> {
            // each bounded tier fills its payload width, so no payload pattern is refused for its own value
            int[][] tiers = { { 2, 2, 5 }, { 3, 4, 21 }, { 4, 8, 277 }, { 5, 12, 4373 }, { 6, 16, 69909 } };
            for ( int[] t : tiers )
            {
                byte[] buffer = new byte[8 + 8];
                WriteStream writer = new WriteStream( buffer, 8 );
                check( writer.serializeBits( new IntRef( 1 << ( t[0] - 1 ) ), t[0] ) );     // the flags: zeros, then this tier's one
                check( writer.serializeBits( new IntRef( ( 1 << t[1] ) - 1 ), t[1] ) );     // the payload, all ones
                writer.flush();

                ReadStream reader = new ReadStream( buffer, (int) writer.getBytesProcessed() );
                IntRef current = new IntRef();
                check( reader.serializeIntRelative( 100, current ), "the all ones payload of " + t[1] + " bits accepted" );
                checkEqual( current.value, 100 + t[2], "it is the tier's last difference" );
                check( reader.serializeEnd(), "and ends the stream" );
            }
        } );

        test( "intRelative: truncated refuses at every stage", () -> {
            // no bits at all
            ReadStream empty = new ReadStream( new byte[8], 0 );
            check( !empty.serializeIntRelative( 100, new IntRef() ), "empty refused" );

            // six flags present, the 32-bit fallback truncated
            byte[] buffer = new byte[8 + 8];
            WriteStream writer = new WriteStream( buffer, 8 );
            check( writer.serializeBits( new IntRef( 0 ), 6 ) );
            writer.flush();
            ReadStream reader = new ReadStream( buffer, 1 );                // 8 bits: flags fit, payload does not
            check( !reader.serializeIntRelative( 100, new IntRef() ), "truncated fallback refused" );
        } );
    }
}

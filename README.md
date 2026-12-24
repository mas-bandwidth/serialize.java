# serialize.java

![serialize.java logo with a packed row of colored blocks](images/serialize.png)

A bitpacking serialization library for **Java**. Part of the serialize
family, wire compatible with the
[C++](https://github.com/mas-bandwidth/serialize),
[C](https://github.com/mas-bandwidth/serialize.c),
[Go](https://github.com/mas-bandwidth/serialize.go),
[C#](https://github.com/mas-bandwidth/serialize.cs),
[Rust](https://github.com/mas-bandwidth/serialize.rs),
[JavaScript](https://github.com/mas-bandwidth/serialize.js),
[Dart](https://github.com/mas-bandwidth/serialize.dart) and
[Elixir](https://github.com/mas-bandwidth/serialize.elixir) libraries —
the same values produce the same bytes in every implementation, so a
stream written by one reads in any other.
[STANDARD.md](STANDARD.md) — a verbatim vendored copy of the
specification in
[mas-bandwidth/serialize](https://github.com/mas-bandwidth/serialize),
which CI checks for drift — is the authority on every byte.

If you would rather not write serialize functions by hand,
[Schema](https://github.com/mas-bandwidth/schema) generates them for Java
and many other languages from one definition of your data. The code it
generates for Java carries its own bit reader and writer, so it does not
need this library.

Version 2.2.0 (`SerializeUtil.VERSION`), implementing format 2.1. Format 2.1 changed
`int_relative` only: releases before 2.2.0 carry format 2.0, and the two misread each
other's `serializeIntRelative` fields, so upgrade both ends together.

If this library helps you, **[please support it](https://www.patreon.com/MasBandwidth/membership)**

## Getting it

serialize.java ships as source today. The implementation is ready and the
package is not yet published: there is no artifact on Maven Central under any
coordinate, and there is no Maven or Gradle build here to produce one.
Publishing it is a separate round.

Eighteen files under `src/serialize/`, zero dependencies, Java 17 language
level. Take it either way:

**Copy the package in** — drop `src/serialize/` into your own source tree and
it compiles with the rest of it, no build changes at all.

**Build a jar** — the same javac line the Makefile uses, against any JDK 17 or
newer:

```sh
git clone https://github.com/mas-bandwidth/serialize.java.git
javac --release 17 -d classes serialize.java/src/serialize/*.java
jar cf serialize.jar -C classes serialize
```

then compile and run against it with `-cp serialize.jar`. Write-side contracts
are `assert` statements, so run with `-ea` while developing and without it in
release — the two shapes the test suite covers.

Pin a release tag rather than tracking `main`. The newest is on the
[releases page](https://github.com/mas-bandwidth/serialize.java/releases): a
release states a format version, and two endpoints interoperate only when they
carry the same one.

## The surface

One package, `serialize`, zero dependencies. The complete family
operation set on three streams — `WriteStream`, `ReadStream` and
`MeasureStream` — sharing the `BitStream` interface, so a single
serialize function writes, reads and measures. Values travel in
primitive-specialized holder cells (`IntRef`, `LongRef`, `BoolRef`,
`FloatRef`, `DoubleRef`) that keep the hot path free of boxing, and in
`Ref<T>` for object values (`String`, the 128-bit pair).
[USAGE.md](USAGE.md) teaches every operation by example.

- **Raw bits**: `serializeBits` (1–32), `serializeBits64` (1–64),
  `serializeAlign`.
- **Ranged integers**: `serializeInt`, `serializeInt64`,
  `serializeInt128` — offset from min in exactly the bit length of the
  range, unsigned-domain arithmetic so ranges wider than 2^63/2^127 are
  exact, zero bits for a degenerate `min == max` range on every width.
- **Unsigned helpers and bool**: `serializeUint8` / `16` / `32` / `64`,
  `serializeUint128` (the `UInt128Value` pair), `serializeBool`.
- **Floats**: `serializeFloat` and `serializeDouble`, finite values
  only, every finite pattern bit exact both ways (-0 and the subnormals
  included), NaN and the infinities refused on read;
  `serializeCompressedFloat`, quantizing in float32 with the standard's
  two roundings on each side, a non-finite decode refused.
- **Bytes and strings**: `serializeBytes` (aligned bulk copy, count
  agreed, not transmitted); `serializeString` (UTF-8 on the wire, an
  embedded NUL and malformed UTF-8 refused on read in every mode, decoded
  strictly, real text round tripped byte for byte).
- **The end**: `serializeEnd`, read after the last field of a packet's
  top-level object — a whole byte left over is refused as
  `trailing_data`, a set bit in the final byte's padding as
  `nonzero_padding`. A writer's end emits nothing.
- **Refusal reasons**: `ReadStream.getRefusal()` names the first
  refusal from the standard's closed list (`Refusal`, spelled
  `past_end`, `value_out_of_range`, `nonzero_padding`, `trailing_data`,
  `non_finite_float`, `invalid_utf8`, `embedded_nul`, `non_canonical`,
  `rejected`).
- **The relative integer**: `serializeIntRelative` — the flag ladder for
  strictly increasing sequences over the domain 0 to 2^31 - 1, one bit
  for a difference of 1, every tier's reconstruction checked on read,
  and the absolute tier refused as `non_canonical` when it carries a
  difference a bounded tier would have taken.
- **Fixed point**: `serializeFixed` at 8/16/32/64-bit storage and
  `serializeFixed128` at 128-bit storage — Q formats, the raw scaled
  integer as an exact ranged offset, byte identical to `serializeInt64`
  wherever storage fits 64 bits.
- **128-bit values**: `Int128Value` / `UInt128Value`, two's complement
  pairs of long halves, mirroring the family's emulated pair types.
- **Utilities**: `SerializeUtil` — `bitsRequired` / `64` / `128`,
  `valueFitsInBits`, zig-zag conversion, `floatBitsAreFinite` /
  `doubleBitsAreFinite`, `compressedFloatParams`, `refusalName`, and
  `copyString`, the family's `serialize_copy_string` (a string bounded to
  a UTF-8 byte budget, never cut inside a character). This is the whole
  public surface IMPLEMENTING.md U15 allows: the reference operations and
  helpers, plus the Java necessities (the holder cells, the 128-bit pair
  types, `Refusal` with `fromSpelling`, the inverse of `refusalName`, and
  `VERSION`, the release metadata).
- **Composition**: `serializeObject`, which runs a nested `Serializer`
  inline and contributes no bytes of its own — no framing, no length
  prefix, no alignment inserted around it.
- **The bitpacker underneath**: `BitWriter` and `BitReader`, the family
  wire in branchless 64-bit window loads. Every stream and both
  bitpackers expose `reset(...)` for allocation-free reuse.

## Quick example

```java
import serialize.*;

final class Player
{
    final IntRef health = new IntRef();
    final BoolRef alive = new BoolRef();
    final FloatRef heading = new FloatRef();
}

static boolean serializePlayer( BitStream stream, Player player )
{
    return stream.serializeInt( player.health, 0, 100 )
        && stream.serializeBool( player.alive )
        && stream.serializeFloat( player.heading );
}

byte[] buffer = new byte[64];                        // length a multiple of 8
WriteStream writer = new WriteStream( buffer, buffer.length );
serializePlayer( writer, player );                   // -> true
writer.flush();                                      // required: the buffer is unspecified until flush
int packetBytes = (int) writer.getBytesProcessed();  // 5 bytes: 7 + 1 + 32 bits

ReadStream reader = new ReadStream( buffer, packetBytes );
boolean ok = serializePlayer( reader, decoded )      // -> true
          && reader.serializeEnd();                  // a packet ends where its object does
```

## Toolchain

The JDK is pinned per project, not taken from the system:
[tending/PINS.md](tending/PINS.md) records the exact version, download
URL and SHA-256. `dist/` is gitignored — re-fetch by the pinned URL,
verify the hash, and unpack so the JDK sits at
`dist/jdk-21.0.12.1/Contents/Home`. The library targets the Java 17
language level (`javac --release 17`), built and tested on the pinned
JDK 21. A plain Makefile drives everything — no Maven, no Gradle:

```
make               # the first three below
make test          # the suite with assertions on, the checked shape
make test-release  # the same suite with assertions off, the release shape
make controls      # the negative controls: sabotaged readers must fail exactly their rule's vectors
make fuzz          # the coverage guided fuzz targets, FUZZ_TIME seconds each (default 60)
make fuzz-control  # the fuzzer's negative control: a planted asymmetry must be caught
make fuzz-sentinel-controls # deterministic first-refusal replay and source controls
```

## Testing

`make fuzz-sentinel-controls` replays 18,145 hostile inputs with assertions on
and off. Both complementary destination patterns must reach the first refusal
of all 33 named read cases, including later members of grouped reads.
Seven copied-reader controls plant destination writes that preserve the first
pattern; the same oracle must catch each under the second pattern. The integer
controls include partial destination writes in the high and low halves.
Nine further source controls prove independent post-refusal checks for
degenerate integer/fixed ranges, align, zero bytes, end, and object composition.
Each probe checks the result, position, reason, and scalar destination (or
that the object callback was never invoked).


`make test` runs the suite with assertions enabled (`-ea`): writer
contracts are `assert` statements, so this is the checked shape.
`make test-release` runs the same suite with assertions disabled — the
release shape, where asserts compile to nothing at runtime, matching the
C++ library's `serialize_assert` under `NDEBUG` — which is what proves
the read side's refusals are checks rather than asserts. Both are CI
gates.

The suite runs every vector in [`conformance/`](conformance), the
family's shared corpus, vendored from mas-bandwidth/serialize and
checked for drift by CI. The directory is discovered at run time rather
than named in the source, and a vector whose operation the runner cannot
drive fails rather than being skipped. An accepted vector must decode to
the stated value and consume the stated bits; a vector marked
`writer = canonical` is re-emitted through the write stream and compared
byte for byte, flush included; a vector carrying `measure_at_least` is
held to that floor on the measure stream; a vector carrying
`writer_input` hands the writer that float and requires the record's
bytes. A refused vector must be refused for the reason it states, must
leave the caller's scalar destination unwritten, and must leave the
stream terminal, which is checked by behavior: every later step refuses
too, and a further read fails, consumes no bits and writes nothing.
Nothing regenerates its own expectations. The suite also pins the
family's golden vectors byte for byte — the golden wire message covering
every operation class and its end, the discriminating compressed-float
vectors (bit patterns, not tolerances), the string pins, every
relative-integer tier, and the fixed point shapes at every group count —
plus a sabotage sweep proving every bit of the golden stream is load
bearing, its padding included, refusal and terminality proofs for hostile
input, and the measure bound.

`make controls` proves the corpus responds. A vector whose operation has
no runner must turn the run red, and for each refusal rule a reader with
that one rule deleted — a string replacement in a scratch copy of the
library, compiled and loaded on its own — must fail exactly the vectors
[`conformance-controls/`](conformance-controls)`<rule>.expected` names,
the same lists the reference holds its own sabotaged readers to.

`make fuzz` is the functional tier's fuzzer, the counterpart of the
reference's libFuzzer harness, on [Jazzer](https://github.com/CodeIntelligenceTesting/jazzer)
(pinned in [tending/PINS.md](tending/PINS.md), fetched and sha256 checked
by the Makefile). [`fuzz/`](fuzz) holds two coverage guided targets, run
with assertions on. `make fuzz-read` is the hostile read: an op program
from the input drives arbitrary bytes through every `ReadStream`
primitive, and it traps on a throw, an accepted value outside its
contract, or a refusal that breaks the refusal contract (no reason, a
reason outside the closed list, a written destination, a stream that
does not stay failed); the same bytes are read twice, from an exact array
and from one with set bits past the end, and the two must agree.
`make fuzz-roundtrip` is the differential round trip: values generated
from the input are written, measured and read back by one serialize body,
and it traps on any asymmetry, a measure that under-measures, a read that
does not end where the writer stopped, and a trailing byte not refused as
`trailing_data`. `make fuzz-control` is its negative control: the round
trip, from an empty corpus, against a scratch copy of the library with
one asymmetry planted, must trap on it within the 60 second smoke budget.
CI runs the control and a 60 second smoke of each target on every push;
`.github/workflows/nightly-fuzz.yml` runs each for an hour nightly with a
cumulative corpus, and uploads crash reproducers on failure.

[`interop/`](interop) takes it further: the CI `interop` job builds the
C++ reference at a pinned release and runs it head to head with this
port. Both halves write the same boundary message — every operation the
standard defines, at its boundary values — and the files must be byte
identical; each then decodes the other's bytes and re-encodes them
exactly; both must refuse every truncation of the other's stream, and the
stream one byte longer; and both run the corpus. The release candidate in this repository exchanges
bytes with the reference on every push, so wire compatibility is
measured rather than asserted. `make interop MODE=write FILE=out.bin`
runs one exchange by hand.

Benchmarking for the serialize family lives in [mas-bandwidth/schema](https://github.com/mas-bandwidth/schema)'s data-driven bench, which measures the generated codecs across every language on one corpus.

## License

[BSD 3-Clause](LICENSE), © Más Bandwidth LLC.

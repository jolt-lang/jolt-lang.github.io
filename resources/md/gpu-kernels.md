A GPU kernel is the body of a `dotimes` that runs on the GPU, for every index at once. `jolt.gpu` uses
Metal on macOS and Vulkan on Linux. It is for work that is large and the same at every index: n-body
steps, image filters, simulation grids. A kernel is written in the same subset of Clojure as a
[native region](/docs/native-regions.html) and is checked when it is compiled, so a kernel whose iterations
could race with each other doesn't compile.

It needs a jolt newer than 0.8.36.

```clojure
(require '[jolt.gpu :as gpu])

(defn saxpy! [a xs ys]
  (gpu/kernel [^float a ^floats xs ^floats ys] [i (alength ys)]
    (aset ys i (+ (* a (aget xs i)) (aget ys i)))))

(with-open [xs (gpu/buffer :float (range 1000))
            ys (gpu/buffer :float 1000)]
  (saxpy! 2.0 xs ys)
  (vec (take 4 (gpu/read ys))))
;=> [0.0 2.0 4.0 6.0]
```

## What it needs

| Platform | Needs |
|---|---|
| macOS | Metal, which comes with the system |
| Linux | the Vulkan loader (`libvulkan.so.1`) and a Vulkan 1.2 driver with `shaderInt64` and `bufferDeviceAddress` |

Nothing has to be installed to compile a kernel. `jolt build` puts compiled kernels in the binary, for
both platforms, and the binary finds the GPU when it runs its first kernel.

`(gpu/available?)` says whether this process can run kernels, and `(gpu/device)` which device it uses.
Without one, running a kernel or making a buffer raises. There is no CPU fallback, so a program that has
to run anywhere checks `available?` and keeps a native region for the other case.

`JOLT_GPU=vulkan` or `JOLT_GPU=metal` picks the backend. When a machine has several Vulkan devices, jolt
takes a discrete GPU first; `JOLT_GPU_DEVICE` picks another by part of its name.

On macOS, use Metal. Vulkan works there too, through MoltenVK, but a freed buffer's memory comes back only
once no kernel is running, and new kernels wait for that.

## Buffers

A kernel's arrays are buffers, in memory that both the CPU and the GPU see. Passing one to a kernel
copies nothing.

| Call | What it does |
|---|---|
| `(gpu/buffer :float n)` | a buffer of `n` zeroes |
| `(gpu/buffer :float coll)` | a buffer with the elements of an array or collection |
| `(gpu/read buf)` | a fresh `float-array`, `int-array` or `long-array` |
| `(gpu/read-into! buf arr)` | the same, into an array you already have |
| `(gpu/write! buf arr)` | copy an array or collection into the buffer, from its start |
| `(gpu/length buf)` | the number of elements |

The kinds are `:float` (32 bits), `:int` (32 bits) and `:long` (64 bits).

A buffer's memory isn't garbage collected. Close it, or make it in `with-open`. Using a closed buffer
raises, and closing one while a kernel is using it frees it when the kernel is done.

Reads and writes do copy, so leave data in buffers between kernels and read only the result.

## Kernels

`(gpu/kernel [params] [i n] body...)` means `(dotimes [i n] body...)` with the iterations in any order. It
answers `nil` once they are all done.

The first vector names the locals the body reads, each with a hint:

| Hint | Meaning |
|---|---|
| `^long`, `^float`, `^boolean` | a scalar (`^double` is accepted, and rounded to a float) |
| `^floats`, `^ints`, `^longs` | a `:float`, `:int` or `:long` buffer |

A kernel takes at most 30 buffers.

Put the hints there and not on the enclosing `defn`, where `^floats` would promise a Jolt array.

The second vector gives the index and how far it counts, which is long arithmetic over the parameters.
Two and three dimensions are `[y h x w]` and `[z d y h x w]`:

```clojure
(defn blur! [src dst w h]
  (gpu/kernel [^floats src ^floats dst ^long w ^long h] [y h x w]
    (let [k (+ x (* y w))]
      (aset dst k
            (if (and (> x 0) (< x (dec w)) (> y 0) (< y (dec h)))
              (* 0.2 (+ (aget src k)
                        (aget src (dec k)) (aget src (inc k))
                        (aget src (- k w)) (aget src (+ k w))))
              (aget src k))))))
```

Three is the most a kernel takes, because Metal and Vulkan run a grid of at most three. A fourth pair is a
compile error. For more dimensions, count over one range and work the indexes out from it:

```clojure
;; n volumes of d x h x w: scale each by its own gain, except for its last x, y and z
(defn scale-volumes! [vols gains n d h w]
  (gpu/kernel [^floats vols ^floats gains ^long n ^long d ^long h ^long w] [i (* n d h w)]
    (let [x (rem i w)
          y (rem (quot i w) h)
          z (rem (quot i (* w h)) d)
          v (quot i (* w h d))]
      (when (and (< x (dec w)) (< y (dec h)) (< z (dec d)))
        (aset vols i (* (aget vols i) (aget gains v)))))))
```

An extent can't depend on another index: `[y h x y]`, a triangle, is a compile error. Run the full
`[y h x w]` and skip the cells you don't want with `when`. On Vulkan, a range larger than the device allows
raises when the kernel is called.

The body is [what a native region can do](/docs/native-regions.html#what_a_region_can_do), your own macros and
[`defnative` helpers](/docs/native-regions.html#helpers) included, with three things left out: a kernel can't
create arrays, call C, or call a helper that is recursive.

## No races

Iterations run at the same time, so two of them must not touch the same cell when one is writing it.
The compiler makes sure of that with one rule:

**A buffer the kernel writes can only be indexed by the iteration's own cells.**

These indexes are allowed:

| Index | Over |
|---|---|
| `i` | `[i n]` |
| `(+ x (* y w))` | `[y h x w]` |
| `(+ x (* w (+ y (* h z))))` | `[z d y h x w]` |
| `(+ (* 3 i) 1)` | `[i n]`: a constant stride, plus an offset below it, as for RGB pixels |

Anything else is a compile error, for reads of that buffer too:

```clojure
(gpu/kernel [^floats xs] [i (alength xs)]
  (aset xs i (aget xs (dec i))))
;; native region: this kernel writes xs, so each iteration may only read its own cells of it, or
;; iterations running at the same time would race: index it by i, or by that times a constant
;; stride plus an offset below the stride (the same stride everywhere); to read other cells,
;; write to a second buffer
```

To read neighbours, read one buffer and write another, as `blur!` does. A buffer the kernel only reads
can be indexed any way you like. Passing the same buffer as both a written parameter and another one
raises when the kernel is called.

## Exceptions

Indexes out of bounds, long overflow and division by zero raise what they raise in a native region, and
so does storing a long that doesn't fit into an `:int` buffer. When several iterations fail, one of them
is reported, and it may not be the first. The others may already have written their cells.

These checks cost little. The compiler leaves out those it can prove needless, and checks what depends on
the arguments once, before the kernel starts.

## Batches

Starting the GPU and waiting for it takes about a quarter of a millisecond, however small the kernel.
`batch` sends many kernels together and waits once:

```clojure
(defn smooth! [a b w h steps]
  (gpu/batch
    (dotimes [_ steps]
      (blur! a b w h)
      (blur! b a w h))))
```

Each kernel sees what the ones before it wrote. In a batch of small kernels, each costs about 10µs.
`gpu/read`, `gpu/write!` and `gpu/fold` inside a batch first run what it has collected. An exception from a
kernel is raised when its batch is sent, not where the kernel was called.

## Reducing to a number

`fold` reduces an expression over a range with `+`, `*`, `max` or `min`:

```clojure
(defn sum-of-squares [xs]
  (gpu/fold + [^floats xs] [i (alength xs)]
    (* (aget xs i) (aget xs i))))
```

Long `+` and `*` raise when a partial result overflows. The GPU adds up chunks of the range, so that can
happen where `reduce` in order would not.

It answers a long or a double, as the expression does. Float additions happen in a different order than in
a sequential loop, so the last digits can differ.

## Floats are 32 bits

Metal has no doubles, so every floating point number in a kernel is a 32-bit float, on Vulkan too. That is
about seven significant digits. A `^double` parameter or a literal such as `0.1` is rounded to a float.

Arithmetic and `Math/sqrt` follow float rules. `Math/sin`, `cos`, `tan`, `exp`, `log`, `pow` and `atan2`
are the device's own versions, less exact than the CPU's and different from one device to another.

Longs are 64 bits, as everywhere else in Jolt.

## When it is worth it

An n-body step, where every body reads every other, in a built binary on an M1 Max:

| Bodies | Native region | GPU, one step | GPU, in a batch |
|---|---|---|---|
| 1,024 | 1.3 ms | 1.1 ms | 0.5 ms |
| 4,096 | 21 ms | 1.9 ms | 1.0 ms |
| 16,384 | 340 ms | 8 to 11 ms | 6.2 ms |

The native region runs on one thread and in doubles.

Use a [native region](/docs/native-regions.html) when one call takes less than about a millisecond on the CPU,
when each step depends on the one before it, or when you need doubles.

On a discrete GPU, buffers are fastest when the driver lets the CPU map the card's own memory (resizable
BAR). Without that they sit in the computer's memory and the GPU reads them over the bus, so a kernel
that does little arithmetic per element may gain nothing.

The first call of a kernel compiles it for the device, which takes some milliseconds.

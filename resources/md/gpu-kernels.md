A GPU kernel is the body of a `dotimes` that runs on the GPU, for every index at once. `jolt.gpu` uses
Metal on macOS and Vulkan on Linux. It is for work that is large and the same at every index: n-body
steps, image filters, simulation grids. A kernel is written in the same subset of Clojure as a
[native region](/docs/native-regions.html) and is checked when it is compiled, so a kernel whose iterations
could race with each other doesn't compile.

It needs jolt 0.8.37. [Matrices](#matrices), vectors in a kernel's body, `:byte` buffers,
[scans](#scans), [`keep-indices!`](#keeping_some_of_the_indexes), `jolt.gpu.matrix`, `jolt.gpu.linalg`
and `jolt.gpu.backprop` need a newer one.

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
| Linux | the Vulkan loader (`libvulkan.so.1`) and a Vulkan 1.2 driver with `shaderInt64` and `bufferDeviceAddress`. Kernels with a `^bytes` parameter also need `storageBuffer8BitAccess`; without it, they raise and the others run |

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
| `(gpu/read buf)` | a fresh `float-array`, `byte-array`, `int-array` or `long-array` |
| `(gpu/read-into! buf arr)` | the same, into an array you already have |
| `(gpu/write! buf arr)` | copy an array or collection into the buffer, from its start |
| `(gpu/length buf)` | the number of elements |

The kinds are `:float` (32 bits), `:byte` (8 bits), `:int` (32 bits) and `:long` (64 bits).

`(gpu/buffer :byte (.getBytes s))` puts a string's bytes in a buffer. A kernel reads a byte as a long, and
bytes are signed, as in Java: use `(bit-and b 0xff)` to compare one with a character above 127.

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
| `^floats`, `^bytes`, `^ints`, `^longs` | a `:float`, `:byte`, `:int` or `:long` buffer |
| `^floats [a n k]` | a buffer with a shape, whose sizes are `n` and `k` ([Matrices](#matrices)) |

A kernel takes at most 30 buffers.

Put the hints there and not on the enclosing `defn`, where `^floats` would promise a Jolt array.

The second vector gives the index and how far it counts, which is long arithmetic over the parameters.
Two and three dimensions are `[y h x w]` and `[z d y h x w]`:

```clojure
(defn blur! [src dst]
  (gpu/kernel [^floats [src h w] ^floats [dst h w]] [y h x w]
    (aset dst y x
          (if (and (> x 0) (< x (dec w)) (> y 0) (< y (dec h)))
            (* 0.2 (+ (aget src y x)
                      (aget src y (dec x)) (aget src y (inc x))
                      (aget src (dec y) x) (aget src (inc y) x)))
            (aget src y x)))))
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

## Matrices

A buffer has a shape. Nested vectors give it one, and so do several sizes:

```clojure
(gpu/buffer :float [[1 2 3] [4 5 6]])   ; 2 rows of 3
(gpu/buffer :float 2 3)                 ; 2 rows of 3 zeroes
```

The elements are kept row after row. Rows of different lengths raise.

| Call | What it does |
|---|---|
| `(gpu/shape buf)` | its sizes, `[2 3]` here |
| `(gpu/->vec buf)` | its elements as nested vectors |
| `(gpu/row buf i)` | row `i`, as a buffer with one dimension less |
| `(gpu/rows buf from to)` | the rows from `from` up to `to` |
| `(gpu/reshape buf 3 2)` | the same elements in another shape |
| `(gpu/col buf j)` | column `j` of a matrix, as a flat buffer |
| `(gpu/submatrix buf i j h w)` | the `h` rows and `w` columns from row `i` and column `j` |
| `(gpu/diagonal buf)` | the diagonal of a matrix, as a flat buffer |
| `(gpu/trans buf)` | the transpose of a matrix |

All but the first two are views. They copy nothing and share the buffer's memory: writing to one writes to
the buffer, closing one does nothing, and it is closed when the buffer is. Views can be taken of views.

A kernel names the sizes in the parameter, and then `aget` and `aset` take an index for each dimension:

```clojure
(defn mat-mul! [a b c]
  (gpu/kernel [^floats [a n k] ^floats [b k m] ^floats [c n m]] [i n j m]
    (aset c i j (loop [p 0 sum 0.0]
                  (if (< p k)
                    (recur (inc p) (+ sum (* (aget a i p) (aget b p j))))
                    sum)))))

(with-open [a (gpu/buffer :float [[1 2 3] [4 5 6]])
            b (gpu/buffer :float [[1 0] [0 1] [2 2]])
            c (gpu/buffer :float 2 2)]
  (mat-mul! a b c)
  (gpu/->vec c))
;=> [[7.0 8.0] [16.0 17.0]]
```

`n`, `k` and `m` are longs that the body and the ranges can use. The buffers supply them, so they aren't
passed in. `k` appears twice, so `a` must have as many columns as `b` has rows, or the call raises:

```clojure
(mat-mul! a a c)
;; IllegalArgumentException: jolt.gpu: k is 3 in a and 2 in b
```

A number in place of a name, `^floats [m 4 4]`, asks for exactly that size, and `_` accepts any. `alength`
of a matrix is its number of rows.

A buffer of any shape can also be passed as a plain `^floats`, which sees one row after another. That suits a
kernel that treats every element alike. The exception is a view whose elements aren't next to each other in
memory, as those of a column usually aren't. It has to go to a parameter that names its sizes, such as `^floats [x n]`,
and `gpu/reshape` refuses it. `gpu/contiguous?` tells which kind a view is.

A buffer that the kernel only reads can be given as a Clojure vector. It is copied to the device for that
call, so use it for small ones:

```clojure
(mat-mul! a [[1 0] [0 1] [2 2]] c)
```

## Vectors in a kernel

A vector literal in the body is a small vector or matrix. Nothing is allocated: each number in it is a
variable of the kernel.

```clojure
(defn rotate! [points angle]
  (gpu/kernel [^floats [points n 2] ^float angle] [i n]
    (let [c (Math/cos angle)
          s (Math/sin angle)
          x (aget points i 0)
          y (aget points i 1)
          [x' y'] [(- (* c x) (* s y)) (+ (* s x) (* c y))]]
      (aset points i 0 x')
      (aset points i 1 y'))))
```

`let` can take a vector apart, a `loop` can carry one, and a `defnative` helper can take and return one. Read
elements with `nth`, `first`, `second`, `get` or `get-in`; `count` works too. An index computed in the kernel
works with `nth`, as long as all the elements have the same type. A vector holds at most 256 numbers; put
bigger tables in a buffer.

## Matrix operations

`jolt.gpu.matrix` has the usual operations of linear algebra, named as in BLAS and
[Neanderthal](https://neanderthal.uncomplicate.org/):

```clojure
(require '[jolt.gpu.matrix :as m])

(m/mm [[1 2] [3 4]] [[0 1] [1 0]])          ; plain vectors: computed on the CPU
;=> [[2 1] [4 3]]

(with-open [a (gpu/buffer :float [[1 2] [3 4]])
            c (m/mm a [[0 1] [1 0]])]       ; a buffer: runs on the GPU, answers a new buffer
  (gpu/->vec c))
;=> [[2.0 1.0] [4.0 3.0]]
```

| Function | Answers |
|---|---|
| `(mm a b)`, `(mm a b c ...)` | the matrix product |
| `(mv a x)` | matrix times vector |
| `(trans a)` | the transpose; of a buffer, a view |
| `(scal alpha x)`, `(axpy alpha x y)` | `alpha x`, and `alpha x + y` |
| `(xpy x y)`, `(sub x y)`, `(mul x y)` | sum, difference and product, element by element |
| `(copy x)` | a copy |
| `(dot x y)`, `(sum x)`, `(asum x)`, `(nrm2 x)` | the dot product, the sum, the sum of magnitudes, the length |
| `(amax x)`, `(iamax x)` | the largest magnitude, and the index of the first element with it |

A new buffer is yours to close. Views work as arguments. All of these except `copy`, `amax` and `iamax` also work inside a kernel, on
its vectors. `rotate!` can be written with `(m/mv [[c (- s)] [s c]] [x y])`.

The functions that end in `!` write into their last argument, a `:float` buffer, and answer it. They make no
new buffers, so prefer them in a loop or a batch:

| Function | Does |
|---|---|
| `(mm! a b c)`, `(mm! alpha a b beta c)` | `c = alpha a b + beta c` |
| `(mv! a x y)`, `(mv! alpha a x beta y)` | `y = alpha a x + beta y` |
| `(rk! alpha x y a)` | adds `alpha` times the product of column `x` and row `y` to `a` |
| `(axpy! alpha x y)`, `(axpby! alpha x beta y)` | `y = alpha x + y`, and `y = alpha x + beta y` |
| `(scal! alpha x)`, `(fill! v x)`, `(copy! x y)`, `(swp! x y)` | scale, fill, copy into `y`, exchange |
| `(mul! x y z)`, `(trans! a b)` | `z = x y` element by element, `b` = the transpose of `a` |
| `(rand-uniform! seed x)`, `(rand-normal! seed x)` | random numbers, the same for the same seed |

The buffer written can't share elements with one of the others. Two columns of one matrix are fine, so
`(m/axpy! 2 (gpu/col a 0) (gpu/col a 1))` adds twice the first column to the second.

## Solving equations

`jolt.gpu.linalg` solves systems of linear equations. It also takes plain vectors or buffers:

```clojure
(require '[jolt.gpu.linalg :as la])

(la/sv [[0 2] [1 0]] [3 5])                 ; the x with a x = b, computed on the CPU
;=> [5.0 1.5]

(with-open [a (gpu/buffer :float [[0 2] [1 0]])
            x (la/sv a [3 5])]              ; on the GPU, answers a new buffer
  (gpu/->vec x))
;=> [5.0 1.5]
```

| Function | Answers |
|---|---|
| `(sv a b)` | the `x` with `a x = b`, for a square `a` |
| `(psv a b)` | the same for a symmetric positive definite `a`, in about half the work |
| `(ls a b)` | the `x` that brings `a x` closest to `b`, for an `a` with more rows than columns (least squares) |
| `(trsv :lower a b)`, `(trsv :upper a b)` | the `x` for one triangle of `a` |
| `(trf a)`, `(ptrf a)` | the LU factors of `a`, and its Cholesky factor |
| `(trs factors b)` | the `x` with `a x = b`, from `a`'s factors |
| `(det a)`, `(tri a)` | the determinant and the inverse, of a matrix or of its factors |

`b` is a vector, or a matrix with one system in each column. None of these change their arguments. To solve
with the same matrix many times, factor it once. Factors made from a buffer hold one, so close them:

```clojure
(with-open [f (la/trf a)
            x (la/trs f b1)
            y (la/trs f b2)]
  ...)
```

A singular matrix raises `ArithmeticException`, and so does one that `ptrf` or `psv` finds isn't positive
definite. Buffers are solved in 32-bit floats, about seven digits, and a matrix close to singular loses many
of them. Plain vectors are solved in doubles.

There are no eigenvalues and no singular value decomposition.

## Backward passes

Jolt has no automatic differentiation, so gradients are written op by op. `jolt.gpu.backprop` has the
backward steps that go with `jolt.gpu.matrix`: RMSNorm, matrix-multiply gradients, mean squared error
gradient and an SGD update.

Like `jolt.gpu.matrix`, plain vectors run on the CPU in doubles. Passing any GPU buffer runs on the GPU in
32-bit floats and answers fresh `:float` buffers to close:

```clojure
(require '[jolt.gpu.backprop :as bp])

(let [[y rinv] (bp/rmsnorm-forward [[2 2]] [1 2] 0.0)
      dy (bp/sq-loss-grad y [[0 0]])
      [dx dg] (bp/rmsnorm-backward [[2 2]] [1 2] dy rinv)]
  {:y y :dx dx :dg dg :g' (bp/sgd [1 2] dg 0.5)})
;=> {:y [[1.0 2.0]], :dx [[-0.75 0.75]], :dg [1.0 2.0], :g' [0.5 1.0]}
```

| Function | Answers |
|---|---|
| `(rmsnorm-forward x g)`, `(rmsnorm-forward x g eps)` | `[y rinv]`, with `y = x * g / rms(x)` row by row and `rinv = 1 / rms(x)` (`eps` defaults to `1e-6`) |
| `(rmsnorm-backward x g dy rinv)` | `[dx dg]` from upstream gradient `dy` and the forward's `x`, `g` and `rinv` |
| `(matmul-grad a b dC)` | `[dA dB]` for `C = a b`: `dC b^T` and `a^T dC` |
| `(sq-loss-grad y t)` | `2 (y - t) / N`, the gradient of `mean((y - t)^2)` over all `N` elements |
| `(sgd p g lr)` | `p - lr g` |

`rmsnorm-forward` and `rmsnorm-backward` take a 1D row `[m]` or a 2D matrix `[n m]`. On the CPU, 1D
`rmsnorm-forward` answers a number for `rinv`; on the GPU it answers a `[1]` buffer, and 1D
`rmsnorm-backward` accepts either. `sq-loss-grad` takes any non-empty shape, and `sgd` takes any shape.

The `!` functions write into `:float` buffers and keep no new buffers around, so prefer them in a training
loop inside `gpu/batch`. Read-only inputs may be buffers, views or plain vectors:

| Function | Does |
|---|---|
| `(rmsnorm-forward! x g y rinv)`, `(... eps)` | writes `y` and `rinv`; answers `y` |
| `(rmsnorm-backward! x g dy rinv dx dg)` | writes `dx` and `dg` in one batch; answers `dg` |
| `(matmul-grad-a! dC b dA)` | `dA = dC b^T`; answers `dA` |
| `(matmul-grad-b! a dC dB)` | `dB = a^T dC`; answers `dB` |
| `(sq-loss-grad! y t dy)` | `dy = 2 (y - t) / N`; answers `dy` |
| `(sgd-step! p g lr)` | `p = p - lr g`; answers `p` |

```clojure
(require '[jolt.gpu :as gpu]
         '[jolt.gpu.backprop :as bp])

(with-open [x (gpu/buffer :float [[2 2]])
            g (gpu/buffer :float [1 2])
            y (gpu/buffer :float 1 2)
            rinv (gpu/buffer :float 1)
            dy (gpu/buffer :float 1 2)
            dx (gpu/buffer :float 1 2)
            dg (gpu/buffer :float 2)]
  (gpu/batch
    (bp/rmsnorm-forward! x g y rinv 0.0)
    (bp/sq-loss-grad! y [[0 0]] dy)
    (bp/rmsnorm-backward! x g dy rinv dx dg)
    (bp/sgd-step! g dg 0.5))
  [(gpu/->vec y) (gpu/->vec dx) (gpu/->vec g)])
;=> [[[1.0 2.0]] [[-0.75 0.75]] [0.5 1.0]]
```

`rmsnorm-backward` and `rmsnorm-backward!` accept a trailing `eps` for symmetry with the forward pass; it is
ignored because `eps` is already in `rinv`. Views with gaps work as arguments (up to three dimensions for
`sq-loss-grad!` and `sgd-step!`). Written buffers can't share memory with inputs read by the same kernel,
and `dx` and `dg` must be distinct buffers.

## No races

Iterations run at the same time, so two of them must not touch the same cell when one is writing it.
The compiler makes sure of that with one rule:

**A buffer the kernel writes can only be indexed by the iteration's own cells.**

In a buffer with a shape, each of the kernel's indexes must have a dimension to itself, the same one in every
access:

| Access | Over |
|---|---|
| `(aset c i j v)` | `[i n j m]` |
| `(aset c j i v)` | `[i n j m]` |
| `(aset c i p v)`, for any `p` | `[i n]`: each iteration has row `i` |
| `(aset c (+ (* 2 i) 1) j v)` | `[i n j m]`: a constant stride, plus an offset below it |

In a flat buffer, these indexes are allowed:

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
so does storing a long that doesn't fit into an `:int` or `:byte` buffer. When several iterations fail, one of them
is reported, and it may not be the first. The others may already have written their cells.

The compiler leaves out the checks it can prove needless, and checks what depends on the arguments once,
before the kernel starts. What is left runs for every access.

That makes a difference for matrices. In `mat-mul!` every index is counted by a loop that stops at that
dimension's size, so no check is left. With flat buffers and `(aget a (+ p (* i k)))` the compiler can't tell,
and three checks stay in the inner loop for each access. On a software Vulkan device the flat version took 11
to 13 times as long. So give a matrix its shape rather than work out its indexes.

## Batches

Starting the GPU and waiting for it takes about a quarter of a millisecond, however small the kernel.
`batch` sends many kernels together and waits once:

```clojure
(defn smooth! [a b steps]
  (gpu/batch
    (dotimes [_ steps]
      (blur! a b)
      (blur! b a))))
```

Each kernel sees what the ones before it wrote. In a batch of small kernels, each costs about 10µs.
`gpu/read`, `gpu/write!`, `gpu/fold` and `gpu/keep-indices!` inside a batch first run what it has collected. An exception from a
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

## Scans

`scan!` is for work where each element depends on all the ones before it, such as running totals. It writes
what `reductions` would, one element for each index:

```clojure
(with-open [xs (gpu/buffer :long [3 4 5 6])
            out (gpu/buffer :long 4)]
  (gpu/scan! + 0 [^longs xs] [i (alength xs)] (aget xs i) out)
  (vec (gpu/read out)))
;=> [0 3 7 12]
```

Element `i` of the output combines the starting value with the elements before `i`. Add `:inclusive true` at
the end to take in element `i` too, which gives `[3 7 12 18]` here.

The arguments are a function, the starting value, a kernel's parameters, one range, an expression that only
reads, and the buffer to write. An expression that makes longs writes to a `:long` buffer. Hint the output
`^ints` or `^bytes` to use a smaller one.

**The function has to be associative**: `(f (f a b) c)` must equal `(f a (f b c))`. The GPU starts in many
places at once and combines the results, so any other function gives wrong answers, and the compiler can't
tell. `+`, `*`, `max`, `min` and `bit-xor` are associative. `-` is not. For your own function, try
`gpu/associates?` on some values in a test. The function doesn't have to be commutative.

As with `fold`, the last digits of float sums can differ, and a long that overflows in a partial result
raises.

### State machines

The function can be a [`defnative` helper](/docs/native-regions.html#helpers), which is enough to run a
state machine over a text. Here is one that finds the bytes inside JSON strings. Its states are 0 outside a
string, 1 inside, and 2 after a backslash inside.

A byte on its own doesn't say what state it leads to, but it does give the next state for each state it could
be read in. Pack those into a long, two bits for each. Doing one byte's table and then another's is again
such a table, and combining tables this way is associative:

```clojure
(require '[jolt.native :refer [defnative]])

(defnative after [table state]
  (bit-and 3 (bit-shift-right table (* 2 state))))

(defnative then [a b]
  (bit-or (after b (after a 0))
          (bit-shift-left (after b (after a 1)) 2)
          (bit-shift-left (after b (after a 2)) 4)))

;; the state after 0, 1 and 2, lowest bits first
(defnative table-of [b]
  (cond (= b 34) 2r010001     ; a quote:     1 0 1
        (= b 92) 2r011000     ; a backslash: 0 2 1
        :else    2r010100))   ; the rest:    0 1 1

(def same-state 2r100100)     ; 0 1 2

(let [text "{\"a\\\"b\": 1}"]
  (with-open [b (gpu/buffer :byte (.getBytes text))
              states (gpu/buffer :byte (count text))]
    (gpu/scan! then same-state [^bytes b] [i (alength b)] (table-of (aget b i)) ^bytes states)
    (println text)
    (println (apply str (map #(bit-and 3 %) (gpu/read states))))))
;; {"a\"b": 1}
;; 00112110000
```

The state before each byte is in the lowest two bits, since the text starts in state 0. With four bits for
each state, 16 states fit in a long.

## Keeping some of the indexes

`keep-indices!` writes the indexes that pass a test to a buffer, in order, and answers how many there are. A
kernel over that many can then work on just those:

```clojure
(with-open [xs (gpu/buffer :long [5 -1 7 -2 9])
            at (gpu/buffer :int 5)
            out (gpu/buffer :long 5)]
  (let [n (gpu/keep-indices! [^longs xs] [i (alength xs)] (pos? (aget xs i)) at)]
    (gpu/kernel [^longs xs ^ints at ^longs out ^long n] [k n]
      (aset out k (aget xs (aget at k))))
    (vec (take n (gpu/read out)))))
;=> [5 7 9]
```

The output is an `:int` or a `:long` buffer. If it is too short for all the indexes, the call raises and
writes nothing.

Neither `scan!` nor `keep-indices!` needs an exception from the rules in [No races](#no_races). Your own
kernels still can't write to an index they read from a buffer; use these two for that kind of work.

[`bench/gpu_json.clj`](https://github.com/jolt-lang/jolt/blob/main/bench/gpu_json.clj) puts them together: it
finds the structural characters of a JSON text and how deeply each is nested.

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
when each step depends on the one before it in a way that [`scan!`](#scans) can't express, or when you need
doubles.

On a discrete GPU, buffers are fastest when the driver lets the CPU map the card's own memory (resizable
BAR). Without that they sit in the computer's memory and the GPU reads them over the bus, so a kernel
that does little arithmetic per element may gain nothing.

The first call of a kernel compiles it for the device, which takes some milliseconds.

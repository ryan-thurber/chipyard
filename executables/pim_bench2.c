// pim_bench: CPU vs. near-memory DMA timing for element-wise matrix ops.
//
// For each op (add, mul) and each size N (32-bit elements; an element-wise op
// does not care whether the N elements are a vector or a sqrt(N) x sqrt(N)
// matrix) it measures:
//   cpu: C_cpu[i] = A[i] op B[i]       in a plain C loop
//   dma8:  C_dma = A op B  by the DMA, 8 B per bus request  (burst = 0, v1)
//   dma64: C_dma = A op B  by the DMA, 64 B per bus request (burst = 1, v2)
// and prints one CSV row per run. Both results are compared at the end of
// run (outside the timed region); mismatches go in that row's `errors` column.
//
// Counters (read in M-mode):
//   cycles    mcycle delta (core clock cycles)
//   instret   minstret delta (instructions retired by the CPU)
//   dmem_req  TileLink requests sent by the D$: line fills (misses) AND
//             uncached MMIO accesses (RocketCore 'D$ miss' event = DCache
//             edge.done(tl_out_a)), so in dma rows it is mostly status polls HPM 2,1
//   dc_stall  cycles a memory instruction waited on the D$          HPM 1,4
//   md_stall  cycles waiting on the multiplier/divider              HPM 1,9
// The HPM encoding is (1 << (bit + 8)) | set, see course benchmarks/hpm.h and
// the EventSets in rocket-chip/src/main/scala/rocket/RocketCore.scala.
#include <stdio.h>
#include <stdint.h>
#include <riscv-pk/encoding.h>

// ---- DMA registers (see TestDma.scala) -------------------------------------
#define DMA_BASE      0x20000000
#define DMA_SRC_REG1  (DMA_BASE + 0x00)
#define DMA_SRC_REG2  (DMA_BASE + 0x08)
#define DMA_DST_REG   (DMA_BASE + 0x10)
#define DMA_LENGTH    (DMA_BASE + 0x18)
#define DMA_CONTROL   (DMA_BASE + 0x20)
#define DMA_IRQ       (DMA_BASE + 0x24)
#define DMA_OP        (DMA_BASE + 0x28)
#define DMA_BURST     (DMA_BASE + 0x2C)
#define REG32(a) (*(volatile uint32_t*)(uintptr_t)(a))
#define REG64(a) (*(volatile uint64_t*)(uintptr_t)(a))

#define OP_ADD 0
#define OP_MUL 1

// ---- Sizes -----------------------------------------------------------------
// Override at build time: make pim_bench.riscv EXTRA_CFLAGS=-DSIZES=1024,4096
// Each must be a multiple of 16 elements (64 B), the burst-mode request size.
// 16 elements = one 64 B burst: shows the fixed cost of offloading.
#ifndef SIZES
#define SIZES 16, 1024, 4096
#endif
static const uint32_t sizes[] = { SIZES };
#define NSIZES (sizeof(sizes) / sizeof(sizes[0]))

#ifndef MAX_N
#define MAX_N 16384      // 64 KiB per array, 16x the 4 KiB D$
#endif

#ifndef STATIC_DENOMINATOR
#define STATIC_DENOMINATOR 1
#endif

// Static globals (not stack) so large N fits. All four arrays live in one pool,
// each offset by an extra 1 KiB. Without the padding every array starts at a
// multiple of 4 KiB, so A[i], B[i] and C[i] all map to the SAME set of the
// 4 KiB direct-mapped D$ and evict each other on every access (measured: one
// miss per load/store). With it they sit 1 KiB apart in the cache, so each
// 64 B line is fetched once - a fair CPU baseline.
#define PAD (1024 / sizeof(uint32_t))
static uint32_t pool[4 * (MAX_N + PAD)] __attribute__((aligned(4096)));
#define A     (pool + 0 * (MAX_N + PAD))
#define B     (pool + 1 * (MAX_N + PAD))
#define C_cpu (pool + 2 * (MAX_N + PAD))
#define C_dma (pool + 3 * (MAX_N + PAD))

// ---- Counters --------------------------------------------------------------
typedef struct { uint64_t cycles, instret, dmem_req, dc_stall, md_stall; } counters_t;

static void hpm_setup(void) {
    write_csr(mhpmevent3, (1ull << (1 + 8)) | 2);   // D$ TL-A requests (misses + MMIO)
    write_csr(mhpmevent4, (1ull << (4 + 8)) | 1);   // D$ blocked
    write_csr(mhpmevent5, (1ull << (9 + 8)) | 1);   // mul/div interlock
}

static inline void read_counters(counters_t *c) {
    c->cycles   = read_csr(mcycle);
    c->instret  = read_csr(minstret);
    c->dmem_req = read_csr(mhpmcounter3);
    c->dc_stall = read_csr(mhpmcounter4);
    c->md_stall = read_csr(mhpmcounter5);
}

static void print_row(const char *op, uint32_t n, const char *impl,
                      const counters_t *s, const counters_t *e, int errors) {
    printf("%s,%u,%s,%lu,%lu,%lu,%lu,%lu,%d\n", op, n, impl,
           (unsigned long)(e->cycles   - s->cycles),
           (unsigned long)(e->instret  - s->instret),
           (unsigned long)(e->dmem_req - s->dmem_req),
           (unsigned long)(e->dc_stall - s->dc_stall),
           (unsigned long)(e->md_stall - s->md_stall),
           errors);
}

// ---- Setup -----------------------------------------------------------------
// Same state before every measured run: inputs regenerated with a fixed seed
// (simple LCG, so both runs see identical data), outputs poisoned. Inputs are
// written last, so only the tail of B is in the 4 KiB D$ when timing starts -
// the same for the CPU and the DMA run.
static void prepare(uint32_t n) {
    for (uint32_t i = 0; i < n; i++) { C_cpu[i] = 0; C_dma[i] = 0xDEADBEEF; }
    uint32_t x = 13313;
    for (uint32_t i = 0; i < n; i++) {
        x = x * 1664525u + 1013904223u; A[i] = x;
        x = x * 1664525u + 1013904223u; B[i] = x;
    }
}

// ---- The two implementations -----------------------------------------------
// noinline keeps each kernel a separate function in pim_bench.dump, so you can
// point at exactly the instructions being timed.
__attribute__((noinline)) static void cpu_add(uint32_t n) {
    for (uint32_t i = 0; i < n; i++) C_cpu[i] = A[i] + B[i];
}
__attribute__((noinline)) static void cpu_mul(uint32_t n) {
    for (uint32_t i = 0; i < n; i++) C_cpu[i] = A[i] * B[i];
}

// Offload: program registers, start, poll until done. The fence makes sure the
// CPU's prior stores are ordered before the start command (the coherence hub
// then lets the DMA see them even if still in the D$). Everything here counts
// as offload overhead and is inside the timed region.
__attribute__((noinline)) static void dma_start(uint32_t op, uint32_t burst, uint32_t n) {
    asm volatile("fence" ::: "memory");
    REG64(DMA_SRC_REG1) = (uintptr_t)A;
    REG64(DMA_SRC_REG2) = (uintptr_t)B;
    REG64(DMA_DST_REG)  = (uintptr_t)C_dma;
    REG32(DMA_LENGTH)   = n * sizeof(uint32_t);
    REG32(DMA_OP)       = op;
    REG32(DMA_BURST)    = burst;
    REG32(DMA_IRQ)      = 0;   // clear pending bit; only set again on completion
    REG32(DMA_CONTROL)  = 1;
    
}

__attribute__((noinline)) static void wait_dma_done() {
	while (REG32(DMA_IRQ) == 0) ;
    REG32(DMA_IRQ) = 0;
    asm volatile("fence" ::: "memory");
}

// Untimed correctness check of one result array against A op B.
static int check(uint32_t op, uint32_t n, const uint32_t *c) {
    int errors = 0;
    for (uint32_t i = 0; i < n; i++)
        if (c[i] != ((op == OP_ADD) ? A[i] + B[i] : A[i] * B[i])) errors++;
    return errors;
}

int main(void) {
	uint32_t c,d,f;
	
    hpm_setup();
    printf("op,N,impl,cycles,instret,dmem_req,dc_stall,md_stall,errors\n");

    int total_errors = 0;
    for (uint32_t op = OP_ADD; op <= OP_MUL; op++) {
        const char *name = (op == OP_ADD) ? "add" : "mul";
        for (uint32_t k = 0; k < NSIZES; k++) {
            uint32_t n = sizes[k];
            if (n > MAX_N || (n % 16)) { printf("skip N=%u\n", n); continue; }
            counters_t s, e;

            // prepare(n);
            // read_counters(&s);
            // if (op == OP_ADD) cpu_add(n); else cpu_mul(n);
			// for (uint32_t i = 0; i < n; i++) {
				// c = i;
				// d = i*2 + 1;
				// f = (d - c) % 5;
			// }
            // read_counters(&e);
            // counters_t cpu_s = s, cpu_e = e;
            // int cpu_err = check(op, n, C_cpu);

            // total_errors += cpu_err;
            // print_row(name, n, "cpu", &cpu_s, &cpu_e, cpu_err);

            for (uint32_t burst = 0; burst <= 1; burst++) {
                prepare(n);
                read_counters(&s);
				
                dma_start(op, burst, n);
				for (uint32_t i = 0; i < n/STATIC_DENOMINATOR; i++) {
					c = i;
					d = i*2 + 1;
					f = (d - c) % 5;
				}
				wait_dma_done();
			
                read_counters(&e);
                int dma_err = check(op, n, C_dma);
                total_errors += dma_err;
                print_row(name, n, burst ? "dma64" : "dma8", &s, &e, dma_err);
            }
        }
    }
    printf(total_errors ? "pim_bench FAILED\n" : "pim_bench done\n");
    return total_errors ? 1 : 0;
}

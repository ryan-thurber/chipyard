package chipyard.example

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.{Parameters, Field, Config}
import freechips.rocketchip.subsystem._
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.tilelink._
import freechips.rocketchip.interrupts._
import freechips.rocketchip.regmapper._
import testchipip.soc.{SubsystemInjector, SubsystemInjectorKey}

case class TestDMAParams(baseAddress: BigInt, beatBytes: Int = 8)

case object TestDMAKey extends Field[Option[TestDMAParams]](None)

class WithTestDMA(baseAddress: BigInt = 0x20000000) extends Config((site, here, up) => {
  case TestDMAKey => Some(TestDMAParams(baseAddress = baseAddress))
})

class TestDMA(params: TestDMAParams)(implicit p: Parameters) extends LazyModule {

  val device = new SimpleDevice("test-dma-device", Seq("ua,test-dma-device"))

  val mmioNode = TLRegisterNode(
    address = Seq(AddressSet(params.baseAddress, 0xfff)),
    device = device,
    beatBytes = params.beatBytes,
    )

  val dmaNode = TLClientNode(Seq(TLMasterPortParameters.v1(Seq(TLClientParameters(
    name = "test-dma", sourceId = IdRange(0, 1))))))

  val intNode = IntSourceNode(IntSourcePortSimple(num = 1, resources = device.int))

  lazy val module = new TestDMAModuleImp(this)
}

class TestDMAModuleImp(outer: TestDMA) extends LazyModuleImp(outer) {

  val (dmaOut, dmaEdge) = outer.dmaNode.out(0)
  val (interrupts, _) = outer.intNode.out(0)

  // Status encodings (read-only to software)
  val STATUS_IDLE = 0.U(32.W)
  val STATUS_BUSY = 1.U(32.W)
  val STATUS_DONE = 2.U(32.W)

  val src_addr1  = RegInit(0.U(64.W))
  val src_addr2  = RegInit(0.U(64.W))
  val dst_addr   = RegInit(0.U(64.W))
  val length     = RegInit(0.U(32.W))
  val status     = RegInit(STATUS_IDLE)
  val control    = RegInit(false.B)
  val op         = RegInit(0.U(2.W))   // 0 = add, 1 = multiply, 2 = GEMV
  val burst      = RegInit(false.B)    // 0 = 8 B per request, 1 = 64 B per request
  val rows       = RegInit(0.U(32.W))  // For GEMV
  val cols       = RegInit(0.U(32.W))  // For GEMV


  // Level-sensitive interrupt line. Set when a transfer finishes, cleared by
  // software writing 0 to the IRQ register (or by starting a new transfer).
  val irqWire = RegInit(false.B)
  interrupts(0) := irqWire

  // NOTE: 64-bit fields must be written with 64-bit stores. The regmapper
  // ignores writes that do not cover every byte of a field.
  outer.mmioNode.regmap(
    0x00 -> Seq(RegField(64, src_addr1,  RegFieldDesc("src_addr1",  "DMA source address 1 (8-byte aligned)"))),
    0x08 -> Seq(RegField(64, src_addr2,  RegFieldDesc("src_addr2",  "DMA source address 2 (8-byte aligned)"))),
    0x10 -> Seq(RegField(64, dst_addr,  RegFieldDesc("dst_addr",  "DMA destination address (8-byte aligned)"))),
    0x18 -> Seq(RegField(32, length,    RegFieldDesc("length",    "Transaction length in bytes (must be a multiple of 8)"))),
    0x1C -> Seq(RegField.r(32, status,  RegFieldDesc("status",    "DMA status: 0=idle, 1=busy, 2=done"))),
    0x20 -> Seq(RegField(1,  control,   RegFieldDesc("control",   "Write 1 to start; self-clears on completion"))),
    0x24 -> Seq(RegField(1,  irqWire,   RegFieldDesc("irq",       "Interrupt pending; write 0 to clear"))),
    0x28 -> Seq(RegField(2,  op,        RegFieldDesc("op",        "Operation: 0=add, 1=multiply (per 32-bit element), 2=GEMV"))),
    0x2C -> Seq(RegField(1,  burst,     RegFieldDesc("burst",     "0: 8 B requests; 1: 64 B requests (length and addresses must be multiples of 64)"))),
    0x30 -> Seq(RegField(32, rows,      RegFieldDesc("rows",      "GEMV: number of rows (M) of A = length of y"))),
    0x34 -> Seq(RegField(32, cols,      RegFieldDesc("cols",      "GEMV: number of columns (N, in 32-bit elements); must be even, or a multiple of 16 in burst mode. length is ignored"))),
    )

  // Element-wise op on two 32-bit lanes packed in a 64-bit beat. Each lane is
  // computed independently and truncated to 32 bits (C uint32_t semantics), so
  // a carry/overflow in one element never spills into its neighbour.
  def laneOp(a: UInt, b: UInt): UInt = {
    def f(x: UInt, y: UInt): UInt = Mux(op === 1.U, (x * y)(31, 0), (x + y)(31, 0))
    Cat(f(a(63, 32), b(63, 32)), f(a(31, 0), b(31, 0)))
  }

  // GEMV: dot product of the two 32-bit lanes in one 64-bit beat, truncated to
  // 32 bits (uint32_t semantics). Lane 0 = low bits = lower address.
  def dotStep(a: UInt, x: UInt): UInt =
    (a(31, 0) * x(31, 0) + a(63, 32) * x(63, 32))(31, 0)

  // Default values for the TileLink port. Chisel requires every output to be
  // driven every cycle; the FSM below overrides these in the states that use
  // the bus (last connection wins).
  dmaOut.a.valid := false.B
  dmaOut.a.bits  := DontCare
  dmaOut.d.ready := false.B

  val s_idle :: s_read_req1 :: s_read_resp1 :: s_read_req2 :: s_read_resp2 :: s_write_req :: s_write_resp :: s_gemv_write :: s_gemv_resp :: s_done :: Nil = Enum(10)
  val state = RegInit(s_idle)

  // The bus is 8 bytes wide: one TileLink "beat" carries 64 bits.
  require(dmaEdge.manager.beatBytes == 8, "TestDMA assumes an 8-byte bus")
  val maxBeats = 8                                  // 64 B burst = 8 beats

  // Request size depends on the mode, and is latched at start so software
  // changing `burst` mid-transfer cannot corrupt a transfer in flight.
  //   burst = 0: lgSize 3 (8 B)  -> 1 beat per request, address step  8
  //   burst = 1: lgSize 6 (64 B) -> 8 beats per request, address step 64
  val burstMode = Reg(Bool())
  val lgSize    = Mux(burstMode, 6.U, 3.U)
  val lastBeat  = Mux(burstMode, (maxBeats - 1).U, 0.U)
  val stepBytes = Mux(burstMode, 64.U, 8.U)

  // One 64-bit word per beat of the current request. In 8 B mode only
  // dataBuffer(0) is used, so behaviour is identical to the original design.
  val dataBuffer = Reg(Vec(maxBeats, UInt(64.W)))
  val beat       = RegInit(0.U(3.W))               // which beat of the request
  val bytesRemaining = RegInit(0.U(32.W))
  // GEMV bookkeeping (all initialised in s_idle when a transfer starts)
  val gemv_mode    = Reg(Bool())          // op === 2 at start
  val xBase        = Reg(UInt(64.W))      // start of x; src_addr2 rewinds here each row
  val rowBytes     = Reg(UInt(32.W))      // cols * 4, latched
  val rowsLeft     = Reg(UInt(32.W))
  val colBytesLeft = Reg(UInt(32.W))
  val acc          = Reg(UInt(32.W))      // running dot product for this row

  // Build the three request types for the current addresses. `legal` is
  // false if the target cannot accept this size; that would be a config bug,
  // so it is checked with an assertion instead of silently sending it.
  val (get1Legal, get1) = dmaEdge.Get(fromSource = 0.U, toAddress = src_addr1, lgSize = lgSize)
  val (get2Legal, get2) = dmaEdge.Get(fromSource = 0.U, toAddress = src_addr2, lgSize = lgSize)
  val (putLegal,  put)  = dmaEdge.Put(fromSource = 0.U, toAddress = dst_addr,  lgSize = lgSize,
                                      data = dataBuffer(beat))
  // GEMV: one 32-bit result. Fill(2, acc) copies acc into both halves of the
  // 64-bit bus; edge.Put builds the byte mask from dst_addr(2).
  val (gemvPutLegal, gemvPut) = dmaEdge.Put(fromSource = 0.U, toAddress = dst_addr,
                                            lgSize = 2.U, data = Fill(2, acc))

  switch(state) {

    is(s_idle) {
      when(control) {
        bytesRemaining := length
        burstMode := burst
        beat    := 0.U
        status  := STATUS_BUSY
        irqWire := false.B

        gemv_mode    := op === 2.U
        xBase        := src_addr2
        rowBytes     := cols << 2          // elements -> bytes
        colBytesLeft := cols << 2
        rowsLeft     := rows
        acc          := 0.U

        // Empty GEMV matrix: nothing to do, finish immediately instead of hanging.
        // (Reads op/rows/cols, not the registers above: those update next cycle.)
        val emptyGemv = op === 2.U && (rows === 0.U || cols === 0.U)
        state := Mux(emptyGemv, s_done, s_read_req1)
      }
    }

    // Read src1: one request, then lastBeat+1 response beats into dataBuffer.
    is(s_read_req1) {
      dmaOut.a.valid := true.B
      dmaOut.a.bits  := get1
      assert(get1Legal, "TestDMA: illegal Get from src1")
      when(dmaOut.a.ready) { state := s_read_resp1 }
    }

    is(s_read_resp1) {
      dmaOut.d.ready := true.B
      when(dmaOut.d.valid) {
        dataBuffer(beat) := dmaOut.d.bits.data
        beat := beat + 1.U
        when(beat === lastBeat) {
          beat  := 0.U
          src_addr1 := src_addr1 + stepBytes
          state := s_read_req2
        }
      }
    }

    // Read src2: combine each arriving beat with the matching src1 beat.
    is(s_read_req2) {
      dmaOut.a.valid := true.B
      dmaOut.a.bits  := get2
      assert(get2Legal, "TestDMA: illegal Get from src2")
      when(dmaOut.a.ready) { state := s_read_resp2 }
    }

    is(s_read_resp2) {
      dmaOut.d.ready := true.B
      when(dmaOut.d.valid) {
        when(gemv_mode) {
          acc := acc + dotStep(dataBuffer(beat), dmaOut.d.bits.data)
        }.otherwise {
          dataBuffer(beat) := laneOp(dataBuffer(beat), dmaOut.d.bits.data)
        }
        beat := beat + 1.U
        when(beat === lastBeat) {
          beat      := 0.U
          src_addr2 := src_addr2 + stepBytes
          when(!gemv_mode) {
            state := s_write_req                    // add/mul path (unchanged)
          }.elsewhen(colBytesLeft <= stepBytes) {
            state := s_gemv_write                   // row finished -> write y[row]
          }.otherwise {
            colBytesLeft := colBytesLeft - stepBytes
            state := s_read_req1                    // next chunk of the same row
          }
        }
      }
    }

    // Write dst: a 64 B PutFullData is lastBeat+1 A-channel beats with the
    // same header and successive data; the target replies with one AccessAck.
    is(s_write_req) {
      dmaOut.a.valid := true.B
      dmaOut.a.bits  := put
      assert(putLegal, "TestDMA: illegal Put to dst")
      when(dmaOut.a.ready) {
        beat := beat + 1.U
        when(beat === lastBeat) {
          beat  := 0.U
          state := s_write_resp
        }
      }
    }

    is(s_write_resp) {
      dmaOut.d.ready := true.B
      when(dmaOut.d.valid) {
        dst_addr := dst_addr + stepBytes
        when(bytesRemaining <= stepBytes) {
          state := s_done
        }.otherwise {
          bytesRemaining := bytesRemaining - stepBytes
          state := s_read_req1
        }
      }
    }

    // GEMV: write one 32-bit result per row.
    is(s_gemv_write) {
      dmaOut.a.valid := true.B
      dmaOut.a.bits  := gemvPut
      assert(gemvPutLegal, "TestDMA: illegal GEMV Put to dst")
      when(dmaOut.a.ready) { state := s_gemv_resp }
    }

    is(s_gemv_resp) {
      dmaOut.d.ready := true.B
      when(dmaOut.d.valid) {               // AccessAck for the write
        dst_addr     := dst_addr + 4.U     // y[row+1]
        src_addr2    := xBase              // rewind x
        colBytesLeft := rowBytes
        acc          := 0.U
        // src_addr1 is already at the start of the next row (A is row-major)
        when(rowsLeft === 1.U) {
          state := s_done
        }.otherwise {
          rowsLeft := rowsLeft - 1.U
          state    := s_read_req1
        }
      }
    }

    is(s_done) {
      status  := STATUS_DONE
      control := false.B
      irqWire := true.B
      state   := s_idle
    }
  }

}

trait CanHavePeripheryTestDMA { this: BaseSubsystem =>

  private val pbus = locateTLBusWrapper(PBUS)
  private val fbus = locateTLBusWrapper(FBUS)

  p(TestDMAKey).foreach { params =>
    val testDMA = fbus { LazyModule(new TestDMA(params)) }
    pbus.coupleTo("testdma-cfg") { testDMA.mmioNode := TLFragmenter(pbus.beatBytes, pbus.blockBytes) := _ }
    fbus.coupleFrom("testdma-stream") { _ := testDMA.dmaNode }
    ibus.fromSync := testDMA.intNode
  }
}

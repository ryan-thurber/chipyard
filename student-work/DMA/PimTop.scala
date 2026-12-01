package chipyard.example

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config.{Parameters, Field, Config}
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.prci._
import freechips.rocketchip.regmapper._
import freechips.rocketchip.subsystem._
import freechips.rocketchip.tilelink._
import freechips.rocketchip.util._

case class PimParams(
  nBanks:   Int    = 4,
  depth:    Int    = 1024,
  ctrlBase: BigInt = 0x50000000L,
  dataBase: BigInt = 0x51000000L
)

case object PimKey extends Field[Option[PimParams]](None)

class WithPim(params: PimParams = PimParams()) extends Config((site, here, up) => {
  case PimKey => Some(params)
})

class PimTL(params: PimParams, beatBytes: Int)(implicit p: Parameters)
    extends ClockSinkDomain(ClockSinkParameters())(p) {
	
  require(beatBytes == 8, "PIM data path assumes an 8-byte bus")
  require(params.nBanks >= 2, "Must have at least two banks")
  require(isPow2(params.nBanks), "Number of banks must be a power of two")
  require(isPow2(params.depth), "Depth must be a power of 2")
  
  val wordBytes = 8
  val dataSize  = BigInt(params.nBanks) * params.depth * wordBytes
  require(dataSize.bitCount == 1, "data window size must be a power of two")
  require(params.dataBase % dataSize == 0, "database must be aligned to the data window size")
  
  val device = new SimpleDevice("pim", Seq("ua, pim"))
  
  val ctrlNode = TLRegisterNode(
    address = Seq(AddressSet(params.ctrlBase, 0xFFF)),
	device = device,
	deviceKey = "reg/control",
	beatBytes = beatBytes)
	
  val dataNode = TLManagerNode(Seq(TLSlavePortParameters.v1(
    managers = Seq(TLSlaveParameters.v1(
	  address         = Seq(AddressSet(params.dataBase, dataSize - 1)),
	  resources       = device.reg("mem"),
	  regionType      = RegionType.UNCACHED,
	  executable      = false,
      supportsGet        = TransferSizes(1, beatBytes),
      supportsPutFull    = TransferSizes(1, beatBytes),
      supportsPutPartial = TransferSizes(1, beatBytes),
	  fifoId          = Some(0))),
	beatBytes = beatBytes)))

  override lazy val module = new PimImpl

  class PimImpl extends Impl {
  withClockAndReset(clockBundle.clock, clockBundle.reset) {
    val nBanks  = params.nBanks
    val depth   = params.depth
    val rowBits = log2Ceil(depth)
  
    val banks = Seq.fill(nBanks)(Module(new PimBank(depth)))
    val allIdle = banks.map(b => !b.io.busy).reduce(_ && _)
  
  
    val opReg   = RegInit(0.U(64.W))
    val rowAReg = RegInit(0.U(64.W))
    val rowBReg = RegInit(0.U(64.W))
    val rowDReg = RegInit(0.U(64.W))
    val lenReg  = RegInit(0.U(64.W))
    val errReg  = RegInit(false.B)
  
    val startPulse = WireDefault(false.B)
  
    val (op, opOk) = PimOp.safe(opReg(0))
    val opInRange  = opReg(63, 3) === 0.U
    val lenOk      = lenReg >= 1.U && lenReg <= depth.U
    val rowsOk     = Seq(rowAReg, rowBReg, rowDReg).map(_ < depth.U).reduce(_ && _)
    val argsOk     = opOk && opInRange && lenOk && rowsOk
  
    val doStart = startPulse && allIdle && argsOk
    when(startPulse) {
	  errReg := !(allIdle && argsOk)
    }
  
    val cmd    = Wire(new PimCmd(rowBits))
    cmd.op     := op
    cmd.rowA   := rowAReg(rowBits - 1, 0)
    cmd.rowB   := rowBReg(rowBits - 1, 0)
    cmd.rowDst := rowDReg(rowBits - 1, 0)
    cmd.len    := lenReg(rowBits, 0)
  
    banks.foreach { b=>
	  b.io.cmd.valid := doStart
	  b.io.cmd.bits  := cmd
    }
  
    val statusRead = RegReadFn(Cat(0.U(62.W), errReg, !allIdle))
    val startWrite = RegWriteFn((valid: Bool, data: UInt) => {
	  when(valid) {
	    startPulse := data(0)
	  }
	  true.B
    })
  
    ctrlNode.regmap(
	  0x00 -> Seq(RegField(64, statusRead, startWrite)),
	  0x08 -> Seq(RegField(64, opReg)),
	  0x10 -> Seq(RegField(64, rowAReg)),
	  0x18 -> Seq(RegField(64, rowBReg)),
	  0x20 -> Seq(RegField(64, rowDReg)),
	  0x28 -> Seq(RegField(64, lenReg))
    )
  
    val (tl, edge) = dataNode.in.head
  
    val wordOffs = log2Ceil(wordBytes)
    val bankBits = log2Ceil(nBanks)
    val addr     = tl.a.bits.address
    val selBank  = addr(wordOffs + bankBits - 1, wordOffs)
    val row      = addr(wordOffs + bankBits + rowBits - 1, wordOffs + bankBits)
    val isWrite  = tl.a.bits.opcode === TLMessages.PutFullData
  
    val sIdle :: sWaitRd :: sResp :: Nil = Enum(3)
    val state = RegInit(sIdle)
    val dBits = Reg(chiselTypeOf(tl.d.bits))
  
    banks.zipWithIndex.foreach { case (b, i) =>
	  b.io.host.req.valid      := state === sIdle && tl.a.valid && selBank === i.U
	  b.io.host.req.bits.row   := row
	  b.io.host.req.bits.write := isWrite
	  b.io.host.req.bits.data  := tl.a.bits.data
	  b.io.host.req.bits.mask  := tl.a.bits.mask
    }
  
    tl.a.ready := state === sIdle && VecInit(banks.map(_.io.host.req.ready))(selBank)
  
    val respValid = banks.map(_.io.host.resp.valid).reduce(_ || _)
    val respData  = Mux1H(banks.map(_.io.host.resp.valid), banks.map(_.io.host.resp.bits))
  
    tl.d.valid := state === sResp
    tl.d.bits  := dBits
  
    switch(state) {
	  is(sIdle) {
	    when(tl.a.fire) {
		  when(isWrite) {
		    dBits := edge.AccessAck(tl.a.bits)
		    state := sResp
		  }.otherwise {
		    dBits := edge.AccessAck(tl.a.bits, 0.U)
		    state := sWaitRd
		  }
	    }
	  }
	  is(sWaitRd) {
	    when(respValid) {
		  dBits.data := respData
		  state := sResp
	    }
	  }
	  is(sResp) {
	    when(tl.d.fire) {
		  state := sIdle
	    }
  	  }
    }
  }
  }
}

trait CanHavePeripheryPim { this: BaseSubsystem =>
  private val pbus = locateTLBusWrapper(PBUS)   // pbus, not sbus/mbus

  val pim = p(PimKey).map { params =>
    val pim = LazyModule(new PimTL(params, pbus.beatBytes)(p))
    pim.clockNode := pbus.fixedClockNode

    // each node gets its own fragmenter
    pbus.coupleTo("pim-ctrl") { pim.ctrlNode := TLFragmenter(pbus.beatBytes, pbus.blockBytes) := _ }
    pbus.coupleTo("pim-data") { pim.dataNode := TLFragmenter(pbus.beatBytes, pbus.blockBytes) := _ }
    pim
  }
}
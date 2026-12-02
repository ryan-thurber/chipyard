package chipyard

import org.chipsalliance.cde.config.{Config}
import freechips.rocketchip.subsystem.{TilesLocated, InSubsystem}
import boom.v3.common.BoomTileAttachParams

// Override memory-side settings on every BOOM v3 tile
class WithPimBoomMemParams(mshrs: Int = 4) extends Config((site, here, up) => {
  case TilesLocated(InSubsystem) => up(TilesLocated(InSubsystem), site) map {
    case tp: BoomTileAttachParams => tp.copy(tileParams = tp.tileParams.copy(
      dcache = tp.tileParams.dcache.map(_.copy(nMSHRs = mshrs))))
    case other => other
  }
})

class PimBaselineBoomConfig extends Config(
  new boom.v3.common.WithNMediumBooms(1) ++
  new chipyard.config.AbstractConfig)

class PimMshr4BoomConfig extends Config(
  new WithPimBoomMemParams(mshrs = 4) ++       // must sit above the core fragment
  new boom.v3.common.WithNMediumBooms(1) ++
  new chipyard.config.AbstractConfig)
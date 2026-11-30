package uk.gov.nationalarchives.tdr.transfer.service.api.model

import uk.gov.nationalarchives.tdr.transfer.service.BaseSpec
import uk.gov.nationalarchives.tdr.transfer.service.api.model.Common._

class CommonSpec extends BaseSpec {
  "TransferFunction" should "contain the correct enums" in {
    val transferFunction = TransferFunction
    val expectedValues = List("errors", "load", "management")

    transferFunction.values.size shouldBe 3
    transferFunction.values.map(_.toString).toList shouldEqual expectedValues
  }

  "TransferManagementFunction" should "contain the correct enums" in {
    TransferManagementFunction.values.map(_.toString).toList shouldEqual List("ingest-complete")
  }
}

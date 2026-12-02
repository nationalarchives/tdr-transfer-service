package uk.gov.nationalarchives.tdr.transfer.service.api.model

object Common {
  object TransferFunction extends Enumeration {
    type TransferFunction = Value
    val Errors: Value = Value("errors")
    val Load: Value = Value("load")
    val Management: Value = Value("management")
  }

  object TransferManagementFunction extends Enumeration {
    type TransferManagementFunction = Value
    val IngestComplete: Value = Value("ingest-complete")
  }
}

package uk.gov.nationalarchives.tdr.transfer.service

import pureconfig.generic.ProductHint
import pureconfig.{CamelCase, ConfigFieldMapping, ConfigSource}
import pureconfig.generic.auto._

object ApplicationConfig {
  implicit def hint[A]: ProductHint[A] = ProductHint[A](ConfigFieldMapping(CamelCase, CamelCase))

  case class Tls(keyStorePath: String)
  case class TransferServiceApi(port: Int, throttleAmount: Int, throttlePerMs: Int, logHeaders: Boolean, logBody: Boolean, tls: Tls)
  case class ConsignmentApi(url: String, consignmentsPaginationLimit: Int)
  case class Auth(url: String, realm: String)
  case class S3(
      awsRegion: String,
      metadataUploadBucketArn: String,
      metadataUploadBucketName: String,
      recordsUploadBucketArn: String,
      recordsUploadBucketName: String,
      endpoint: String,
      transferErrorsBucketName: String,
      consignmentExportBucketName: String,
      aclHeaderValue: String,
      ifNoneMatchHeaderValue: String
  )
  case class Schema(dataLoadSharePointLocation: String, hardDriveLocation: String, networkDriveLocation: String)
  case class TransferConfiguration(
      maxNumberRecords: Int,
      maxConsignmentsWithoutSeries: Int,
      maxIndividualFileSizeMb: Int,
      maxTransferSizeMb: Int,
      ignoreSiteNameBodies: String,
      overrideIncludeTopLevelFolder: Boolean
  )
  case class Cors(permittedOrigins: List[String])
  case class Sqs(endpoint: String, aggregateProcessingQueueUrl: String, externalEventHandlingQueueUrl: String)
  case class Tags(dr2IngestKey: String, dr2IngestValue: String)
  case class FeatureAccessBlocks(blockApiDocumentation: Boolean, blockTdrCustomTags: Boolean, blockServiceEndpoints: Boolean, blockIngestComplete: Boolean)
  case class ErrorMessagePatterns(
      consignmentAccessDenied: String,
      inCorrectUploadState: String,
      transfersWithoutSeries: String,
      functionAccessDenied: String
  )
  case class FeatureAccessControls(sharePointUpload: Boolean, transferErrors: Boolean)

  case class Configuration(
      auth: Auth,
      transferServiceApi: TransferServiceApi,
      consignmentApi: ConsignmentApi,
      s3: S3,
      schema: Schema,
      transferConfiguration: TransferConfiguration,
      cors: Cors,
      sqs: Sqs,
      tags: Tags,
      featureAccessBlocks: FeatureAccessBlocks,
      errorMessagePatterns: ErrorMessagePatterns,
      featureAccessControls: FeatureAccessControls
  )

  val appConfig: Configuration = ConfigSource.default.load[Configuration] match {
    case Left(value)  => throw new RuntimeException(s"Failed to load transfer service application configuration ${value.prettyPrint()}")
    case Right(value) => value
  }
}

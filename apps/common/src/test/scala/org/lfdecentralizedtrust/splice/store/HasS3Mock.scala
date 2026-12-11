package org.lfdecentralizedtrust.splice.store

import com.digitalasset.canton.logging.NamedLogging
import com.digitalasset.canton.{BaseTest, FutureHelpers, HasExecutionContext}
import com.github.luben.zstd.ZstdInputStream
import io.grpc.netty.shaded.io.netty.buffer.{ByteBufInputStream, Unpooled}
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach, EitherValues, Suite}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.model.{
  Delete,
  DeleteObjectsRequest,
  ListObjectsRequest,
  ObjectIdentifier,
}
import com.adobe.testing.s3mock.testcontainers.S3MockContainer
import org.lfdecentralizedtrust.splice.config.S3Config
import org.testcontainers.containers.wait.strategy.Wait
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.util.ByteString

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import scala.annotation.tailrec
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*
import scala.jdk.FutureConverters.*
import cats.syntax.traverse.*

trait HasS3Mock
    extends NamedLogging
    with FutureHelpers
    with EitherValues
    with BaseTest
    with BeforeAndAfterAll
    with BeforeAndAfterEach
    with HasExecutionContext { this: Suite =>

  def s3ConfigMock(bucket: String = "bucket") = S3Config(
    "http://127.0.0.1:9090",
    bucket,
    Region.US_EAST_1.toString,
    "mock_id",
    "mock_key",
  )

  private var container: Option[S3MockContainer] = None
  override def beforeAll(): Unit = startContainer()
  override def afterAll(): Unit = container.foreach(_.stop)
  override def beforeEach(): Unit = clearBuckets()

  val initialBuckets: Seq[String] = Seq("bucket")

  private def startContainer() = {
    val c = new S3MockContainer("4.11.0")
      .withInitialBuckets(initialBuckets.mkString(","))
      .withExposedPorts(9090)
      .withEnv(
        Map(
          "debug" -> "true"
        ).asJava
      )
      .waitingFor(
        Wait
          .forHttp("/")
          .forPort(9090)
          .forStatusCode(200)
          .withStartupTimeout(java.time.Duration.ofMinutes(5))
      )

    c.setPortBindings(Seq("9090:9090").asJava)
    c.start()

    c.followOutput { frame =>
      // The log check takes any `token=...` for a leaked secret, also the
      // continuation token of a listing with more than one page.
      val output = HasS3Mock.continuationToken.replaceAllIn(
        frame.getUtf8String,
        "continuation-token=hidden",
      )
      logger.debug(s"[s3Mock] $output")
    }
    container = Some(c)
    c
  }

  private def clearBuckets(): Unit = {

    initialBuckets
      .map { bucket =>
        val client = S3BucketConnection(s3ConfigMock(bucket), loggerFactory).s3Client

        val listRequest =
          ListObjectsRequest.builder().bucket(s3ConfigMock(bucket).bucketName).build()
        (for {
          list <- client.listObjects(listRequest).asScala
          objs = list.contents().asScala.map { obj =>
            ObjectIdentifier.builder().key(obj.key()).build()
          }
          deleteObjRequest = DeleteObjectsRequest
            .builder()
            .bucket(s3ConfigMock(bucket).bucketName)
            .delete(
              Delete.builder().objects(objs.asJava).build()
            )
            .build()
          _ <-
            if (list.contents().asScala.isEmpty) { Future.successful(()) }
            else { client.deleteObjects(deleteObjRequest).asScala }
        } yield {
          ()
        })
      }
      .sequence
      .futureValue

  }

  def readUncompressAndDecode[T](
      s3BucketConnection: S3BucketConnectionForTests,
      decoder: String => Either[io.circe.Error, T],
  )(key: String)(implicit tag: reflect.ClassTag[T], as: ActorSystem): Array[T] = {
    val compressed = s3BucketConnection.readFullObject(key).futureValue
    uncompressAndDecode(compressed, decoder)
  }

  def uncompressAndDecode[T](
      compressed: ByteString,
      decoder: String => Either[io.circe.Error, T],
  )(implicit tag: reflect.ClassTag[T]): Array[T] = {
    val zis = new ZstdInputStream(
      new ByteBufInputStream(Unpooled.wrappedBuffer(compressed.asByteBuffer))
    )
    val buffer = new Array[Byte](16384)
    val out = new ByteArrayOutputStream()

    @tailrec
    def readAll(): Unit = {
      val bytesRead = zis.read(buffer)
      if (bytesRead != -1) {
        out.write(buffer, 0, bytesRead)
        readAll()
      }
    }

    try {
      readAll()
      val uncompressed = ByteBuffer.wrap(out.toByteArray)
      val allContractsStr = StandardCharsets.UTF_8.newDecoder().decode(uncompressed).toString
      val allContracts = allContractsStr.split("\n")
      allContracts.map(decoder(_).value)
    } finally {
      zis.close()
    }
  }
}

object HasS3Mock {
  private val continuationToken = "continuation-token=[^&\\s\"\\\\]*".r
}

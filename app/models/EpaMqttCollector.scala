package models

import akka.actor._
import com.github.nscala_time.time.Imports.{DateTime, DateTimeFormat, LocalTime}
import com.google.inject.assistedinject.Assisted
import models.Protocol.ProtocolParam
import org.eclipse.paho.client.mqttv3._
import play.api._
import play.api.libs.json._

import java.nio.file.Files
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.{Duration, FiniteDuration, MINUTES, SECONDS}
import scala.concurrent.{Future, blocking}

case class EpaMqttConfig2(topic: String, user: String, password: String)

object EpaMqttCollector2 extends DriverOps {
  val logger = Logger(this.getClass)
  val defaultGroup = "_"

  implicit val r1: Reads[EventConfig] = Json.reads[EventConfig]
  implicit val w1: OWrites[EventConfig] = Json.writes[EventConfig]
  implicit val write: OWrites[EpaMqttConfig2] = Json.writes[EpaMqttConfig2]
  implicit val read: Reads[EpaMqttConfig2] = Json.reads[EpaMqttConfig2]
  val timeout = 15

  override def getMonitorTypes(param: String): List[String] = {
    List("LAT", "LAT", "PM25")
  }

  override def verifyParam(json: String): String = {
    val ret = Json.parse(json).validate[EpaMqttConfig2]
    ret.fold(
      error => {
        logger.error(s"MQTT2: ${JsError.toJson(error)}")
        throw new Exception(JsError.toJson(error).toString())
      },
      param => {
        Json.toJson(param).toString()
      })
  }

  override def getCalibrationTime(param: String): Option[LocalTime] = None

  override def factory(id: String, protocol: ProtocolParam, param: String)(f: AnyRef): Actor = {
    assert(f.isInstanceOf[Factory])
    val config = validateParam(param)
    val f2 = f.asInstanceOf[Factory]
    f2(id, protocol, config)
  }

  def validateParam(json: String): EpaMqttConfig2 = {
    val ret = Json.parse(json).validate[EpaMqttConfig2]
    ret.fold(
      error => {
        logger.error(s"MQTT2: ${JsError.toJson(error)}")
        throw new Exception(JsError.toJson(error).toString())
      },
      param => param)
  }

  sealed trait MqttMessage2

  trait Factory {
    def apply(id: String, protocolParam: ProtocolParam, config: EpaMqttConfig2): Actor
  }

  case class HandleMessage(message: String) extends MqttMessage2

  case object CreateClient extends MqttMessage2

  case object ConnectBroker extends MqttMessage2

  case object SubscribeTopic extends MqttMessage2

  case object CheckTimeout extends MqttMessage2
}

import javax.inject._

class EpaMqttCollector2 @Inject()(monitorOp: MonitorOp, alarmOp: AlarmOp,
                                  recordOp: RecordOp, dataCollectManagerOp: DataCollectManagerOp,
                                  mqttSensorOp: MqttSensorOp,
                                  groupOp: GroupOp,
                                  monitorTypeOp: MonitorTypeOp)
                                 (@Assisted id: String,
                                  @Assisted protocolParam: ProtocolParam,
                                  @Assisted config: EpaMqttConfig2) extends Actor with MqttCallback {
  val logger = Logger(this.getClass)

  logger.info(s"EpaMqttCollector Start ${config.topic}")
  import EpaMqttCollector2._

  var mqttClientOpt: Option[MqttAsyncClient] = None
  var lastDataArrival: DateTime = DateTime.now

  self ! CreateClient

  def receive = handler(MonitorStatus.NormalStat, Map.empty[String, Sensor])

  def handler(collectorState: String, sensorMap: Map[String, Sensor]): Receive = {
    case CreateClient =>
      logger.info(s"Init Mqtt client ${protocolParam.host.get} ${config.toString}")
      val url = if (protocolParam.host.get.contains(":"))
        s"tcp://${protocolParam.host.get}"
      else
        s"tcp://${protocolParam.host.get}:1883"

      import org.eclipse.paho.client.mqttv3.persist.MqttDefaultFilePersistence
      import org.eclipse.paho.client.mqttv3.{MqttAsyncClient, MqttException}
      val tmpDir = Files.createTempDirectory(MqttAsyncClient.generateClientId()).toFile.getAbsolutePath
      logger.info(s"$id uses $tmpDir as tempDir")
      val dataStore = new MqttDefaultFilePersistence(tmpDir)
      try {
        mqttClientOpt = Some(new MqttAsyncClient(url, MqttAsyncClient.generateClientId(), dataStore))
        mqttClientOpt foreach {
          client =>
            client.setCallback(this)
        }
        self ! ConnectBroker
      } catch {
        case e: MqttException =>
          logger.error("Unable to set up client: " + e.toString)
          import scala.concurrent.duration._
          alarmOp.log(alarmOp.instStr(id), alarmOp.Level.ERR, s"無法連接:${e.getMessage}")
          context.system.scheduler.scheduleOnce(Duration(1, MINUTES), self, CreateClient)
      }
    case ConnectBroker =>
      Future {
        blocking {
          mqttClientOpt map {
            client =>
              val conOpt = new MqttConnectOptions
              conOpt.setUserName(config.user)
              conOpt.setPassword(config.password.toCharArray)
              conOpt.setAutomaticReconnect(true)
              conOpt.setCleanSession(false)
              try {
                val conToken = client.connect(conOpt, null, null)
                conToken.waitForCompletion()
                logger.info(s"MqttCollector $id: Connected")
                self ! SubscribeTopic
              } catch {
                case ex: Exception =>
                  logger.error("connect broker failed.", ex)
                  context.system.scheduler.scheduleOnce(Duration(1, MINUTES), self, ConnectBroker)
              }
          }
        }
      }

    case SubscribeTopic =>
      Future {
        blocking {
          mqttClientOpt map {
            client =>
              try {
                val subToken = client.subscribe(config.topic, 2, null, null)
                subToken.waitForCompletion()
                logger.info(s"MqttCollector $id: Subscribed")
              } catch {
                case ex: Exception =>
                  logger.error("Subscribe failed", ex)
                  context.system.scheduler.scheduleOnce(Duration(1, MINUTES), self, SubscribeTopic)
              }
          }
        }
      }

    case SetState(id, state) =>
      logger.warn(s"$id ignore $self => $state")
      context become handler(state, sensorMap)

    case HandleMessage(message) =>
      messageHandler(message, sensorMap)
  }

  override def postStop(): Unit = {
    mqttClientOpt foreach {
      client =>
        logger.info("Disconnecting")
        val discToken: IMqttToken = client.disconnect(null, null)
        discToken.waitForCompletion()
    }
  }

  override def connectionLost(cause: Throwable): Unit = {
  }

  override def messageArrived(topic: String, message: MqttMessage): Unit = {
    try {
      lastDataArrival = DateTime.now
      self ! HandleMessage(new String(message.getPayload))
    } catch {
      case ex: Exception =>
        logger.error("failed to handleMessage", ex)
    }

  }

  override def deliveryComplete(token: IMqttDeliveryToken): Unit = {

  }

  private def messageHandler(payload: String, sensorMap: Map[String, Sensor]): Unit = {
    val mtMap = Map[String, String](
      "pm2_5" -> MonitorType.PM25,
      "pm10" -> MonitorType.PM10,
      "humidity" -> MonitorType.HUMID,
      "temperature" -> MonitorType.TEMP,
      "voc" -> MonitorType.VOC
    )
    implicit val read = Json.reads[EpaMessage]
    val ret = Json.parse(payload).validate[EpaMessage]
    ret.fold(err => logger.error(JsError.toJson(err).toString),
      message => {
        val location = Seq(MtRecord(MonitorType.LAT, message.lat, MonitorStatus.NormalStat),
          MtRecord(MonitorType.LNG, message.lon, MonitorStatus.NormalStat))
        val mainRecord = if (mtMap.contains(message.id))
          Seq(MtRecord(mtMap(message.id), message.value.head, MonitorStatus.NormalStat))
        else
          Seq.empty


        val mtDataList: Seq[MtRecord] = mainRecord ++ location
        val rawTime = DateTime.parse(message.time, DateTimeFormat.forPattern("YYYY-MM-dd HH:mm:ss"))
        val time = rawTime.withSecondOfMinute(0)
        logger.debug(s"receive $message")
        if (sensorMap.contains(message.deviceId)) {
          val sensor = sensorMap(message.deviceId)
          val mtList = mtDataList.map(_.mtName)
          val monitor = monitorOp.map(sensor.monitor)
          if (monitor.location.isEmpty)
            monitor.location = Some(Seq(message.lat, message.lon))

          if (!mtList.forall(monitor.monitorTypes.contains(_))) {
            monitor.monitorTypes = Set(monitor.monitorTypes ++ mtList: _*).toSeq
          }
          monitorOp.upsert(monitor)
          val recordList = {
            val location = Some(Seq(message.lon, message.lat))
            RecordList(time.toDate, mtDataList, monitor._id, RecordListID(time.toDate, monitor._id), location = location)
          }
          val f = recordOp.upsertRecord(recordList)(recordOp.MinCollection)
          f.onFailure(ModelHelper.errorHandler)
        }else
          logger.debug(s"ignore deviceId = ${message.deviceId}")
      })
  }

  /*
  {"deviceId": "120280000126",
  "deviceName": "358310513521915_PMO_2",
  "lat": 23.6521883,
  "time": "2026-11-29 01:04:47",
  "lon": 121.41785,
  "id": "temperature_main",
  "value": [35.07]}

  {"deviceId": "120280000126",
  "deviceName": "358310513521915_PMO_2",
  "lat": 23.6521883,
  "time": "2026-11-29 01:04:47",
  "lon": 121.41785,
  "id": "humidity_main",
  "value": [35.03]}
   */

  private case class EpaMessage(deviceId: String, lat: Double, lon: Double, time: String, id: String, value: Seq[Double])
}

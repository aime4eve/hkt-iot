
/* Includes ------------------------------------------------------------------*/
#include "gps.h"
#include "systick.h"
#include "uart.h"
#include "gpio.h"
#include "control_center.h"
#include "communicate.h"
#include "math.h"
#include <ctype.h> /* for isdigit() */
#include "time.h"

#include "LoRaWAN_ATCMD.h"

u8 gps_rmc[100];
time_t gps_stamp;

static u8 processRMC(char *field[], struct gps_fix_t *session);
static struct gps_fix_t gps_l76k;

/* convergence filter state: a single fix is never reported directly,
 * fixes are merged into a converged point unless they drift too far */
static struct
{
	double lat;  /* converged latitude, degrees */
	double lon;  /* converged longitude, degrees */
	u8 have;     /* anchor point established */
	u8 valid;    /* converged point is reportable */
	u8 warmup;   /* fixes dropped right after (re)acquisition */
	u16 accept;  /* fixes merged into converged point */
	u8 reject;   /* consecutive fixes rejected as drift */
} gps_conv;

/* approx distance in meters between two lat/lon points (equirectangular) */
static double gps_distance_m(double lat1, double lon1, double lat2, double lon2)
{
	double dlat = (lat2 - lat1) * 111194.9;
	double dlon = (lon2 - lon1) * 111194.9 * cos(lat1 * DEG_2_RAD);
	return sqrt(dlat * dlat + dlon * dlon);
}

/* clear convergence state at the start of each locate window */
static void gps_converge_reset(void)
{
	memset(&gps_conv, 0, sizeof(gps_conv));
}

/* feed one valid fix into the convergence filter */
static void gps_converge_feed(double lat, double lon)
{
	double d;
	double gate;

	/* drop the first fixes right after (re)acquisition: they are the
	 * noisiest ones (few satellites, worst HDOP) */
	if (gps_conv.warmup < GPS_CONV_WARMUP_FIXES)
	{
		gps_conv.warmup++;
		DEBUG_TRACE(LOG_TAG, "Gps Conv: warmup drop #%d lat=%.6f lon=%.6f",
					gps_conv.warmup, lat, lon);
		return;
	}

	if (!gps_conv.have)
	{
		/* first fix: anchor only, not reportable yet */
		gps_conv.lat = lat;
		gps_conv.lon = lon;
		gps_conv.have = 1;
		gps_conv.accept = 1;
		gps_conv.reject = 0;
		gps_conv.valid = 0;
		DEBUG_TRACE(LOG_TAG, "Gps Conv: anchor lat=%.6f lon=%.6f", lat, lon);
		return;
	}

	/* tighten the drift gate while stationary: true position cannot move,
	 * so a tighter gate suppresses slow correlated wander */
	gate = (gps_l76k.speed < GPS_STATIONARY_SPEED_MPS)
			   ? GPS_DRIFT_THRESHOLD_STAY_M
			   : GPS_DRIFT_THRESHOLD_M;

	d = gps_distance_m(gps_conv.lat, gps_conv.lon, lat, lon);
	if (d <= gate)
	{
		/* within drift gate: merge into converged point (running average) */
		gps_conv.accept++;
		gps_conv.lat += (lat - gps_conv.lat) / gps_conv.accept;
		gps_conv.lon += (lon - gps_conv.lon) / gps_conv.accept;
		gps_conv.reject = 0;
		if (gps_conv.accept >= GPS_CONV_MIN_ACCEPT)
			gps_conv.valid = 1;
		DEBUG_TRACE(LOG_TAG, "Gps Conv: accept #%d d=%.1fm gate=%.0fm lat=%.6f lon=%.6f",
					gps_conv.accept, d, gate, gps_conv.lat, gps_conv.lon);
	}
	else
	{
		/* drift too large: reject and keep converging on the current point */
		gps_conv.reject++;
		DEBUG_TRACE(LOG_TAG, "Gps Conv: reject #%d d=%.1fm gate=%.0fm lat=%.6f lon=%.6f",
					gps_conv.reject, d, gate, lat, lon);
		if (gps_conv.reject >= GPS_CONV_MAX_REJECT)
		{
			/* convergence failed N times in a row: adopt latest fix as new anchor */
			gps_conv.lat = lat;
			gps_conv.lon = lon;
			gps_conv.accept = 1;
			gps_conv.reject = 0;
			gps_conv.valid = 0;
			DEBUG_TRACE(LOG_TAG, "Gps Conv: re-anchor to latest lat=%.6f lon=%.6f", lat, lon);
		}
	}
}

void nmea_add_checksum(char *sentence)
/* add NMEA checksum to a possibly  *-terminated sentence */
{
	unsigned char sum = '\0';
	char c, *p = sentence;

	if (*p == '$' || *p == '!')
	{
		p++;
	}
	while (((c = *p) != '*') && (c != '\0'))
	{
		sum ^= c;
		p++;
	}
	*p++ = '*';
	(void)snprintf(p, 5, "%02X\r\n", (unsigned)sum);
}

void nmea_write(struct gps_fix_t *session, char *buf)
/* ship a command to the GPS, adding * and correct checksum */
{
	(void)strlcpy(session->msgbuf, buf, sizeof(session->msgbuf));
	if (session->msgbuf[0] == '$')
	{
		(void)strlcat(session->msgbuf, "*", sizeof(session->msgbuf));
		nmea_add_checksum(session->msgbuf);
	}
	else
		(void)strlcat(session->msgbuf, "\r\n", sizeof(session->msgbuf));
	session->msgbuflen = strlen(session->msgbuf);
	Gps_SendData((u8 *)session->msgbuf, session->msgbuflen);
}

// Galaxy configuration
void set_gps_galaxy(u8 galaxy)
{
	char vaule[] = {"$PCAS04,3*1A\r\n"};
	vaule[8] = galaxy + 0x30;
	nmea_write(&gps_l76k, vaule);
}

void set_gps_restart(void)
{
	char vaule[] = {"$PCAS10,0*1C\r\n"};
	Gps_SendCMD(vaule);
}

/**
 * @brief  处理来自串口接收到的数据
 * @param
 * @retval
 */
void fromGpsDataHandle(u8 *buffer, u16 size)
{
	int num = 0;
	//$ NMEA 语句的起始字段（Hex 0x24）
	//	if (buffer[0] == 0x24)
	{
		// DEBUG_TRACE(LOG_TAG, "Recv Uart Gps Data: %s", (char *)buffer);
		// cmd_split((char *)buffer + 1, ",", splitBuf, &num);
		memset(&splitBuf, 0, sizeof(splitBuf));
		cmd_split((char *)buffer, "$", splitBuf, &num);
		for (int i = 0; i < num; i++)
		{
			if (strstr(splitBuf[i], "RMC"))
			{
				memcpy(gps_rmc, splitBuf[i], strlen(splitBuf[i]));
				memset(&splitBuf, 0, sizeof(splitBuf));
				cmd_split((char *)gps_rmc, ",", splitBuf, &num);
				processRMC(splitBuf, &gps_l76k);
				break;
			}
		}
	}
}

#define DD(s) ((int)((s)[0] - '0') * 10 + (int)((s)[1] - '0'))

/* sentence supplied ddmmyy, but no century part
 *
 * return: 0 == OK,  greater than zero on failure
 */
static int gps_ddmmyy(char *ddmmyy, struct tm *time)
{
	int yy;
	int mon;
	int mday;
	int year;
	unsigned i; /* NetBSD complains about signed array index */

	if (NULL == ddmmyy)
	{
		return 1;
	}
	for (i = 0; i < 6; i++)
	{
		/* NetBSD 6 wants the cast */
		if (0 == isdigit((int)ddmmyy[i]))
		{
			/* catches NUL and non-digits */
			/* Telit HE910 can set year to "-1" (1999 - 2000) */
			// DEBUG_TRACE(WARN_TAG,
			// 			"gps_ddmmyy(%s), malformed date", ddmmyy);
			return 2;
		}
	}
	/* check for termination */
	if ('\0' != ddmmyy[6])
	{
		/* missing NUL */
		// DEBUG_TRACE(WARN_TAG,
		// 			"gps_ddmmyy(%s), malformed date", ddmmyy);
		return 3;
	}

	/* should be no defects left to segfault DD() */
	yy = DD(ddmmyy + 4);
	mon = DD(ddmmyy + 2);
	mday = DD(ddmmyy);

	year = 2000 + yy;

	/* 32 bit systems will break in 2038.
	 * Telix fails on GPS rollover to 2099, which 32 bit system
	 * can not handle.  So wrap at 2080.  That way 64 bit systems
	 * work until 2080, and 2099 gets reported as 1999.
	 * since GPS epoch started in 1980, allows for old NMEA to work.
	 */
	if (2080 <= year)
	{
		year -= 100;
	}

	if ((1 > mon) || (12 < mon))
	{
		DEBUG_TRACE(WARN_TAG, "gps_ddmmyy(%s), malformed month", ddmmyy);
		return 4;
	}
	else if ((1 > mday) || (31 < mday))
	{
		DEBUG_TRACE(WARN_TAG, "gps_ddmmyy(%s), malformed day", ddmmyy);
		return 5;
	}
	else
	{
		// DEBUG_TRACE(LOG_TAG, "gps_ddmmyy(%s) sets year %d", ddmmyy, year);
		time->tm_year = year - 1900;
		time->tm_mon = mon - 1;
		time->tm_mday = mday;
		Timestamp = mktime(time);
		stamp_to_date(Timestamp + 8 * 60 * 60, time);
		time->tm_year += 1900;
		time->tm_mon += 1;
		// time->tm_year = year;
		// time->tm_mon = mon;
		// time->tm_mday = mday;
	}
	// DEBUG_TRACE(LOG_TAG, "gps_ddmmyy(%s) %d-%d-%d, timestamp: %ld", ddmmyy, time->tm_year, time->tm_mon, time->tm_mday, Timestamp);
	return 0;
}

/* update from a UTC time
 *
 * return: 0 == OK,  greater than zero on failure
 */
static int gps_hhmmss(char *hhmmss, struct tm *time)
{
	int i;

	if (NULL == hhmmss)
	{
		return 1;
	}
	for (i = 0; i < 6; i++)
	{
		/* NetBSD 6 wants the cast */
		if (0 == isdigit((int)hhmmss[i]))
		{
			/* catches NUL and non-digits */
			DEBUG_TRACE(WARN_TAG,
						"gps_hhmmss(%s), malformed time", hhmmss);
			return 2;
		}
	}
	/* don't check for termination, might have fractional seconds */

	time->tm_hour = DD(hhmmss);
	time->tm_min = DD(hhmmss + 2);
	time->tm_sec = DD(hhmmss + 4);

	//	timespec_t gps_time;

	//	gps_time.tv_sec = 0;
	//	if ('.' == hhmmss[6] &&
	//		/* NetBSD 6 wants the cast */
	//		0 != isdigit((int)hhmmss[7]))
	//	{
	//		i = atoi(hhmmss + 7);
	//		sublen = strlen(hhmmss + 7);
	//		gps_time.tv_nsec = (long)i * (long)pow(10.0, 9 - sublen);
	//	}
	//	else
	//	{
	//		gps_time.tv_nsec = 0;
	//	}

	return 0;
}

/* process a pair of latitude/longitude fields starting at field index BEGIN
 * The input fields look like this:
 *     field[0]: 4404.1237962
 *     field[1]: N
 *     field[2]: 12118.8472460
 *     field[3]: W
 * input format of lat/lon is NMEA style  DDDMM.mmmmmmm
 * yes, 7 digits of precision from survey grade GPS
 *
 * return: 0 == OK, non zero is failure.
 */
static int do_lat_lon(char *field[], struct gps_fix_t *out)
{
	double d, m;
	double lon;
	double lat;

	if ('\0' == field[0][0] ||
		'\0' == field[1][0] ||
		'\0' == field[2][0] ||
		'\0' == field[3][0])
	{
		return 1;
	}

	lat = atof(field[0]);
	m = 100.0 * modf(lat / 100.0, &d);
	lat = d + m / 60.0;
	if ('S' == field[1][0])
		lat = -lat;

	lon = atof(field[2]);
	m = 100.0 * modf(lon / 100.0, &d);
	lon = d + m / 60.0;
	if ('W' == field[3][0])
		lon = -lon;

	if (0 == isfinite(lat) ||
		0 == isfinite(lon))
	{
		return 2;
	}

	out->latitude = lat;
	out->longitude = lon;
	return 0;
}

/* Recommend Minimum Course Specific GPS/TRANSIT Data */
static u8 processRMC(char *field[], struct gps_fix_t *session)
{
	/*
	 * RMC,225446.33,A,4916.45,N,12311.12,W,000.5,054.7,191194,020.3,E,A*68
	 * 1     225446.33    Time of fix 22:54:46 UTC
	 * 2     A            Status of Fix:
	 *                     A = Autonomous, valid;
	 *                     D = Differential, valid;
	 *                     V = invalid
	 * 3,4   4916.45,N    Latitude 49 deg. 16.45 min North
	 * 5,6   12311.12,W   Longitude 123 deg. 11.12 min West
	 * 7     000.5        Speed over ground, Knots
	 * 8     054.7        Course Made Good, True north
	 * 9     181194       Date of fix ddmmyy.  18 November 1994
	 * 10,11 020.3,E      Magnetic variation 20.3 deg East
	 * 12    A            FAA mode indicator (NMEA 2.3 and later)
	 *                     see faa_mode() for possible mode values
	 * 13    V            Nav Status (NMEA 4.1 and later)
	 *                     A=autonomous,
	 *                     D=differential,
	 *                     E=Estimated,
	 *                     M=Manual input mode
	 *                     N=not valid,
	 *                     S=Simulator,
	 *                     V = Valid
	 * *68        mandatory nmea_checksum
	 *
	 * SiRF chipsets don't return either Mode Indicator or magnetic variation.
	 */
	char status = field[2][0];

	switch (status)
	{
	default:
		/* missing */
		/* FALLTHROUGH */
	case 'V':
		/* Invalid */
		session->status = 0;
		break;
	case 'D':
		/* Differential Fix */
		/* FALLTHROUGH */
	case 'A':
		/* Valid Fix */
		/*
		 * The MTK3301, Royaltek RGM-3800, and possibly other
		 * devices deliver bogus time values when the navigation
		 * warning bit is set.
		 */
		// if ('\0' != field[1][0] &&
		// 	'\0' != field[9][0])
		// {
		// 	struct tm gps_time;
		// 	if (0 == gps_hhmmss(field[1], &gps_time) &&
		// 		0 == gps_ddmmyy(field[9], &gps_time))
		// 	{
		// 		/* got a good data/time */
		// 		systime.tm_hour = gps_time.tm_hour;
		// 		systime.tm_min = gps_time.tm_min;
		// 		systime.tm_sec = gps_time.tm_sec;

		// 		systime.tm_mday = gps_time.tm_mday;
		// 		systime.tm_mon = gps_time.tm_mon - 1;
		// 		systime.tm_year = gps_time.tm_year;

		// 		DEBUG_TRACE(LOG_TAG, "Update GPS RMC UTC Time %d-%d-%d-%d:%d:%d",
		// 					systime.tm_year, systime.tm_mon + 1, systime.tm_mday, systime.tm_hour, systime.tm_min, systime.tm_sec);
		// 	}
		// }
		/* else, no point to the time only case, no regressions with that */

		/* parse speed first: the convergence filter uses it for the
		 * stationary drift gate and needs the current sentence's value */
		if ('\0' != field[7][0])
		{
			session->speed = atof(field[7]) * KNOTS_TO_MPS;
		}
		if (0 == do_lat_lon(&field[3], session))
		{
			/* we have at least a 2D fix */
			/* might cause blinking */
			session->mode = MODE_2D;
			session->status = 1;
			/* raw fix goes through the convergence filter before use */
			gps_converge_feed(session->latitude, session->longitude);
		}
		else
		{
			session->mode = MODE_NO_FIX;
		}
		if ('\0' != field[8][0])
		{
			session->track = atof(field[8]);
		}

		/* get magnetic variation */
		if ('\0' != field[10][0] &&
			'\0' != field[11][0])
		{
			session->magnetic_var = atof(field[10]);

			switch (field[11][0])
			{
			case 'E':
				/* no change */
				break;
			case 'W':
				session->magnetic_var = -session->magnetic_var;
				break;
			default:
				/* huh? */
				session->magnetic_var = NAN;
				break;
			}
			if (0 == isfinite(session->magnetic_var) ||
				0.09 >= fabs(session->magnetic_var))
			{
				/* some GPS set 0.0,E, or 0,w instead of blank */
				session->magnetic_var = NAN;
			}
		}

		/*
		 * This copes with GPSes like the Magellan EC-10X that *only* emit
		 * GPRMC. In this case we set mode and status here so the client
		 * code that relies on them won't mistakenly believe it has never
		 * received a fix.
		 */
		//		if (0 != isfinite(session->altHAE) ||
		//			0 != isfinite(session->altMSL))
		//		{
		//			/* we probably have at least a 3D fix */
		//			/* this handles old GPS that do not report 3D */
		//			session->mode = MODE_3D;
		//		}
		DEBUG_TRACE(LOG_TAG, "RMC: ddmmyy=%s hhmmss=%s lat=%f lon=%f speed=%f track=%f mode=%d var=%.1f status=%d",
					field[9], field[1],
					session->latitude,
					session->longitude,
					session->speed,
					session->track,
					session->mode,
					session->magnetic_var,
					session->status);
	}
	return 0;
}

void Gps_Handler(void)
{
	static u32 startTimer;
	static u16 wait_result_count; /* 500ms per count */
	if (startTimer > get_syspant_ms() || !device_t.powerState)
		return;
	startTimer = get_syspant_ms() + 500;
	if (startTimer >= 86400000)
		startTimer = 0;

	/* start a new locate window only when idle: a period event arriving
	 * during an ongoing locate is ignored until that locate finishes */
	if (!wait_result_count && gps_stamp <= Timestamp)
	{
		gps_stamp = Timestamp + device_t.gpsLocateInterval * 60; 
		GPIO_GPS_PWR_CTRL_H;									 // 开始GPS模块
		GPIO_GPS_BPWR_CTRL_H;
		gps_l76k.latitude = 0; // 清除历史定位记录
		gps_l76k.longitude = 0;
		gps_converge_reset(); // 清除收敛滤波状态

		wait_result_count = GPS_LOCATE_TIMEOUT_S * 2; /* 180s timeout @ 500ms */
		DEBUG_TRACE(LOG_TAG, "Open Gps Mode Power, Next Read Timestamp: %d, Now Timestamp: %d", gps_stamp, Timestamp);
	}
	if (wait_result_count)
	{
		wait_result_count--;
		DEBUG_TRACE(LOG_TAG, "Wait Gps Mode Result: %d", wait_result_count);
		if (!wait_result_count || gps_conv.valid)
		{
			wait_result_count = 0;
			GPIO_GPS_PWR_CTRL_L;
			// gps_stamp = Timestamp + device_t.gpsLocateInterval * 60;
			DEBUG_TRACE(LOG_TAG, "Close Gps Mode Power, Next Read Timestamp: %d, Now Timestamp: %d", gps_stamp, Timestamp);
			if (gps_conv.valid) // 上报收敛后的定位点，单个点不再直接生效
			{
				if (gps_conv.lon >= 0)
					device_t.sensor_t.longitude = gps_conv.lon * 1000000;
				else
					device_t.sensor_t.longitude = (u32)(fabs(gps_conv.lon) * 1000000) | 0x80000000;

				if (gps_conv.lat >= 0)
					device_t.sensor_t.latitude = gps_conv.lat * 1000000;
				else
					device_t.sensor_t.latitude = (u32)(fabs(gps_conv.lat) * 1000000) | 0x80000000;
			}
			else
			{
				device_t.sensor_t.latitude = 0;
				device_t.sensor_t.longitude = 0;
			}
			if (GpsBatch_ModeEnabled()) // 模式2：定位点入批次缓存，攒满GPS_BATCH_RECORDS条才上报（失败点0,0占位）
			{
				if (GpsBatch_PushRecord(device_t.sensor_t.latitude, device_t.sensor_t.longitude))
					device_t.syncDeviceState = 1;
			}
			else
			{
				device_t.syncDeviceState = 1;
			}
		}
	}
}

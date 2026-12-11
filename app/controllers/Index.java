package controllers;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.inject.Inject;

import play.Configuration;
import play.Logger;
import play.api.libs.iteratee.Enumerator;
import play.core.j.JavaResults;
import play.db.DB;
import play.mvc.Controller;
import play.mvc.Result;

public class Index extends Controller {
	private static final int STREAM_CHUNK_SIZE = 64 * 1024;
	
	// At most this many chunks wait for a slow client (64 KiB * 64 = 4 MiB per download).
	private static final int STREAM_MAX_QUEUED_CHUNKS = 64;
	
	// With auto commit off, PostgreSQL uses a cursor and fetches this many rows per round trip.
	private static final int FETCH_SIZE = 5000;

	// Flush several times per batch to keep data flowing. Derived from FETCH_SIZE so the last
	// flush of a batch falls exactly at its end, before the next (slow) fetch: the whole batch
	// then reaches the client while the database works. Keep FETCH_SIZE divisible by 5.
	private static final int FLUSH_EVERY_ROWS = FETCH_SIZE / 5;

	private static final String ERROR_LINE = "\"FOUT: export onvolledig\";";
	
	private final ExecutorService csvExecutor = Executors.newCachedThreadPool(runnable -> {
		Thread thread = new Thread(runnable, "csv-stream");
		thread.setDaemon(true);
		return thread;
	});
	
	private String whereClause;
	
	private final String filenamePrefix;
	
	private final String sqlTemplate;
	
	@Inject
	public Index(Configuration config) {
		whereClause = config.getString("sql.whereClause");
		if(whereClause != null) whereClause = whereClause.trim();
		
		Logger.info("whereClause: " + whereClause);
		
		filenamePrefix = config.getString("output.filenamePrefix");
		String sqlFile = config.getString("sql.file");
		
		Logger.info("Using configuration: filenamePrefix=" + filenamePrefix + ", sqlFile=" + sqlFile);
		
		StringBuilder sqlTemplateBuilder = new StringBuilder();
		
		try(BufferedReader br = new BufferedReader(new FileReader(sqlFile))) {
			String line;
			while ((line = br.readLine()) != null) {
				if(line.contains("%WHERE_CLAUSE%")) line = line.replace("%WHERE_CLAUSE%", whereClause);
				
				sqlTemplateBuilder
					.append(" ")
					.append(line.trim());
			}
		} catch(RuntimeException e) {
			throw e;
		} catch(Exception e) {
			throw new RuntimeException("couldn't read sql file", e);
		}
		
		sqlTemplate = sqlTemplateBuilder.toString();
	}
	
	public Result index() {
		String dateStartParam = request().getQueryString("date_start");
		String dateEndParam = request().getQueryString("date_end");
		
		Logger.info("the date start param is: " + dateStartParam);
		Logger.info("the date end param is: " + dateEndParam);
		
		boolean useDateFilter = dateStartParam != null && dateEndParam != null && whereClause != null;
		
		String sql = (dateStartParam == null || dateEndParam == null) && whereClause != null
				? sqlTemplate.replace(whereClause, "")
				: sqlTemplate;
		
		// Parse the dates now, so invalid input fails here and not halfway a stream.
		Timestamp dateStart = useDateFilter ? convertStringToTimestamp(dateStartParam, false) : null;
		Timestamp dateEnd = useDateFilter ? convertStringToTimestamp(dateEndParam, true) : null;
		
		String uuid = UUID.randomUUID().toString();
		
		LocalDateTime now = LocalDateTime.now();
		String dateTime = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm"));
		
		response().setHeader(
				"Content-Disposition", "attachment; filename=\"" + 
				filenamePrefix + dateTime + ".csv\"");
		
		StreamingPipe pipe = new StreamingPipe(STREAM_CHUNK_SIZE, STREAM_MAX_QUEUED_CHUNKS);
		
		csvExecutor.execute(() -> {
			Logger.info("streaming csv: " + uuid);

			// Deliberately not try-with-resources: that would close the writer before the catch
			// runs, and closing sends the normal end of the stream. The client would then get a
			// truncated CSV that looks complete. Only close after success; on failure, fail()
			// ends the stream with an error instead.
			BufferedWriter writer = new BufferedWriter(
					new OutputStreamWriter(pipe.getOutputStream(), StandardCharsets.UTF_8));
			try {
				writeCsv(sql, dateStart, dateEnd, writer, uuid);
				writer.close();
				Logger.info("finished streaming csv: " + uuid);
			} catch(Throwable t) {
				writeErrorLine(writer);
				pipe.fail(t);
				Logger.error("streaming csv failed: " + uuid, t);
			}
		});
		
		// Not ok(InputStream): in Play 2.4 that loses an error thrown by the stream, so the
		// response hangs instead of being aborted. With an explicitly chunked result the error
		// reaches Play, which then closes the connection without the final chunk, so the
		// client sees an incomplete download instead of a truncated CSV that looks complete.
		Enumerator<byte[]> body = JavaResults.chunked(pipe.getInputStream(), STREAM_CHUNK_SIZE);
		return new Status(JavaResults.Ok().chunked(body, JavaResults.writeBytes("text/csv; charset=utf-8")));
	}
	
	private void writeCsv(String sql, Timestamp dateStart, Timestamp dateEnd, BufferedWriter writer, String uuid)
			throws SQLException, IOException {
		try(
			Connection connection = DB.getConnection(false);
			PreparedStatement stmt = connection.prepareStatement(sql);
		) {
			Logger.info("auto commit: " + connection.getAutoCommit());
			
			if(dateStart != null && dateEnd != null) {
				stmt.setTimestamp(1, dateStart);
				stmt.setTimestamp(2, dateEnd);
			}
			
			stmt.setFetchSize(FETCH_SIZE);
			
			Logger.info("executing query for: " + uuid);
			Logger.info("free memory before query: " + Runtime.getRuntime().freeMemory());
			try(ResultSet rs = stmt.executeQuery()) {
				Logger.info("free memory after query: " + Runtime.getRuntime().freeMemory());
				handleResultSet(rs, writer, uuid);
			}
		}
	}
	
	private void handleResultSet(ResultSet rs, BufferedWriter writer, String uuid) throws SQLException, IOException {
		Logger.info("writing file: " + uuid);
		Logger.info("free memory before writing: " + Runtime.getRuntime().freeMemory());
		ResultSetMetaData rsm = rs.getMetaData();

		// Each line is built completely before it is written, so a failure halfway a row
		// never leaves half a row in the output: the error line always starts on a new line.
		StringBuilder line = new StringBuilder();
		for(Integer i = 1; i < rsm.getColumnCount() + 1; i++) {
			line.append("\"").append(rsm.getColumnName(i)).append("\";");
		}
		line.append(System.lineSeparator());
		writer.write(line.toString());
		// Send the header right away, so the client (and proxy) receive bytes immediately.
		writer.flush();

		long rowCount = 0;
		while(rs.next()) {
			line.setLength(0);
			for(Integer i = 1; i < rsm.getColumnCount() + 1; i++) {
				Object o = rs.getObject(i);
				appendField(o, line);
			}
			line.append(System.lineSeparator());
			writer.write(line.toString());

			if(++rowCount % FLUSH_EVERY_ROWS == 0) {
				writer.flush();
			}
		}

		Logger.info("rows written for " + uuid + ": " + rowCount);
	}

	private void appendField(Object o, StringBuilder line) {
		if(o instanceof String) {
			String text = (String) o;

			if(text.endsWith("\"")) {
				text = text + "\"";
			}

			line.append("\"").append(text.replaceAll("[\\t\\n\\r]", " ")).append("\";");
		} else if(o == null) {
			line.append("\"\";");
		} else {
			line.append("\"").append(o).append("\";");
		}
	}

	/**
	 * Marks the CSV as incomplete inside the data itself. A proxy can turn the aborted
	 * response into a normal end (Traefik does), so the client can't always tell from the
	 * download. Deliberately without the reason: that can contain sensitive details.
	 */
	private void writeErrorLine(BufferedWriter writer) {
		try {
			writer.write(ERROR_LINE + System.lineSeparator());
			writer.flush();
		} catch(Throwable t) {
			// Best effort: if the client is already gone, nobody will read it anyway.
		}
	}
	
	private Timestamp convertStringToTimestamp(String dateAsString, boolean endDate) {
		LocalDate parsedDate = LocalDate.parse(dateAsString, DateTimeFormatter.ofPattern("yyyy-MM-dd"));
		LocalDate actualDate = endDate ? parsedDate.plusDays(1) : parsedDate;
		return Timestamp.valueOf(actualDate.atStartOfDay());
	}
}

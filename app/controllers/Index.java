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
import play.db.DB;
import play.mvc.Controller;
import play.mvc.Result;

public class Index extends Controller {
	private static final int STREAM_CHUNK_SIZE = 64 * 1024;
	
	// At most this many chunks wait for a slow client (64 KiB * 64 = 4 MiB per download).
	private static final int STREAM_MAX_QUEUED_CHUNKS = 64;
	
	private static final int FLUSH_EVERY_ROWS = 1000;
	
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
			try(BufferedWriter writer = new BufferedWriter(
					new OutputStreamWriter(pipe.getOutputStream(), StandardCharsets.UTF_8))) {
				writeCsv(sql, dateStart, dateEnd, writer, uuid);
				Logger.info("finished streaming csv: " + uuid);
			} catch(Throwable t) {
				Logger.error("streaming csv failed: " + uuid, t);
				pipe.fail(t);
			}
		});
		
		return ok(pipe.getInputStream(), STREAM_CHUNK_SIZE).as("text/csv; charset=utf-8");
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
			
			// With auto commit off, PostgreSQL uses a cursor and fetches this many rows at a time.
			stmt.setFetchSize(5000);
			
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
		for(Integer i = 1; i < rsm.getColumnCount() + 1; i++) {
			writer.write("\"" + rsm.getColumnName(i) + "\";");
		}
		
		writer.write(System.lineSeparator());
		// Send the header right away, so the client (and proxy) receive bytes immediately.
		writer.flush();
		
		long rowCount = 0;
		while(rs.next()) {	
			for(Integer i = 1; i < rsm.getColumnCount() + 1; i++) {
				Object o = rs.getObject(i);
				writeLine(o, writer);
			}
			
			writer.write(System.lineSeparator());
			
			if(++rowCount % FLUSH_EVERY_ROWS == 0) {
				writer.flush();
			}
		}
		
		Logger.info("rows written for " + uuid + ": " + rowCount);
	}
	
	private void writeLine(Object o, BufferedWriter writer) throws IOException {
		if(o instanceof String) {
			String text = (String) o;
			
			if(text.endsWith("\"")) {
				text = text + "\"";
			}
			
			text = "\"" + text.replaceAll("[\\t\\n\\r]", " ") + "\";";
			writer.write(text);
		} else if(o == null) {
			String text = "\"" + "" + "\";";
			writer.write(text);
		} else {
			String text = "\"" + o + "\";";
			writer.write(text);
		}
	}
	
	private Timestamp convertStringToTimestamp(String dateAsString, boolean endDate) {
		LocalDate parsedDate = LocalDate.parse(dateAsString, DateTimeFormatter.ofPattern("yyyy-MM-dd"));
		LocalDate actualDate = endDate ? parsedDate.plusDays(1) : parsedDate;
		return Timestamp.valueOf(actualDate.atStartOfDay());
	}
}

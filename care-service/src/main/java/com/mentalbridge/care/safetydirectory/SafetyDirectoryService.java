package com.mentalbridge.care.safetydirectory;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.LookupRequest;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.LookupResponse;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.ProviderRequest;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.State;
import com.mentalbridge.care.shared.ApiException;

@Service
public class SafetyDirectoryService {
	static final String AREA_WORDING = "Cơ sở trong khu vực đã chọn";
	static final String NEAR_WORDING = "Cơ sở gần vị trí bạn chia sẻ";
	static final String SAFETY_GUIDANCE = "Nếu bạn cảm thấy mình không an toàn hoặc có nguy cơ gây hại cho bản thân, hãy chủ động liên hệ dịch vụ khẩn cấp hoặc cơ sở y tế phù hợp tại khu vực của bạn.";
	static final String LIMITATION = "MentalBridge không cung cấp dịch vụ ứng cứu khẩn cấp, không giám sát con người 24/7 và không tự động liên hệ bên thứ ba.";

	private final SafetyDirectoryClient client;

	public SafetyDirectoryService(SafetyDirectoryClient client) {
		this.client = client;
	}

	public LookupResponse lookup(LookupRequest request, String correlationId) {
		validate(request);
		var result = client.lookup(correlationId,
				new ProviderRequest(trim(request.provinceCode()), trim(request.districtCode()), trim(request.manualLocation()),
						rounded(request.nearLocation())));
		return response(request, result.state(), result.entries());
	}

	private void validate(LookupRequest request) {
		if (request == null || request.trigger() == null) invalid("trigger");
		boolean selected = request.provinceCode() != null;
		boolean manual = request.manualLocation() != null;
		boolean near = request.nearLocation() != null;
		if ((selected ? 1 : 0) + (manual ? 1 : 0) + (near ? 1 : 0) != 1
				|| (request.districtCode() != null && !selected)
				|| (selected && blank(request.provinceCode())) || (manual && blank(request.manualLocation()))
				|| (request.districtCode() != null && blank(request.districtCode()))) invalid("location");
		if (length(request.provinceCode()) > 32 || length(request.districtCode()) > 32 || length(request.manualLocation()) > 120) invalid("location");
		if (near && (!coordinate(request.nearLocation().latitude(), 90)
				|| !coordinate(request.nearLocation().longitude(), 180))) invalid("nearLocation");
	}

	static boolean coordinate(Double value, double maximum) {
		return value != null && Double.isFinite(value) && value >= -maximum && value <= maximum;
	}

	private static SafetyDirectoryContract.Location rounded(SafetyDirectoryContract.Location location) {
		return location == null ? null : new SafetyDirectoryContract.Location(
				Math.round(location.latitude() * 100) / 100.0, Math.round(location.longitude() * 100) / 100.0);
	}

	private void invalid(String field) {
		throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Invalid safety directory lookup",
				List.of(new ApiException.FieldViolation(field, "INVALID_LOCATION", "Select one supported location input")));
	}

	private LookupResponse response(LookupRequest request, State state, List<SafetyDirectoryContract.Entry> entries) {
		return new LookupResponse(request.trigger(), state, request.nearLocation() == null ? AREA_WORDING : NEAR_WORDING,
				SAFETY_GUIDANCE, LIMITATION, entries);
	}

	private static boolean blank(String value) { return value == null || value.isBlank(); }
	private static int length(String value) { return value == null ? 0 : value.trim().length(); }
	private static String trim(String value) { return value == null ? null : value.trim(); }
}

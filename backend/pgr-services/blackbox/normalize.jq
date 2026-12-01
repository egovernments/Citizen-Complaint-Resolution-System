# Replaces the values that legitimately change from run to run (generated ids, clock readings)
# with placeholders, so a response or message can be compared with the recorded snapshot.
# Fixed ids from the fixtures and stubs (1111..., 2222..., 3333..., 4444...) are kept.
def is_random_uuid:
  type == "string"
  and test("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
  and (test("^(1{8}|2{8}|3{8}|4{8})-") | not);

def norm:
  walk(
    if type == "object" then
      with_entries(
        if (.key | test("(?i)(time|date)$")) and (.value | type == "number") and .value > 1790000000000 then .value = "<clock-ms>"
        elif (.key == "eventTime" or (.key | test("_at$"))) and (.value | type == "string")
             and (.value | test("^[0-9]{4}-[0-9]{2}-[0-9]{2}T")) then .value = "<clock-iso>"
        elif .key == "date" and (.value | type == "string") then .value = "<clock-date>"
        elif .key == "x-correlation-id" then .value = "<correlation-id>"
        else . end)
    elif is_random_uuid then "<uuid>"
    else . end);

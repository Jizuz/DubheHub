-- 极简测试运行器：不依赖 busted/luarocks，lua 5.4 直接可用。
-- 约定：tests/*_test.lua 返回函数表 { name = function() ... assert(...) end }
-- 用法：lua tests/run.lua

local function scan(dir)
    local names = {}
    local p = io.popen("ls -1 " .. dir .. " 2>/dev/null")
    if not p then
        return names
    end
    for line in p:lines() do
        if line:match("_test%.lua$") then
            table.insert(names, dir .. "/" .. line)
        end
    end
    p:close()
    return names
end

local passed, failed = 0, 0
local failures = {}

for _, file in ipairs(scan("tests")) do
    local chunk, err = loadfile(file)
    if not chunk then
        failed = failed + 1
        table.insert(failures, file .. " 加载失败: " .. tostring(err))
    else
        local ok, cases = pcall(chunk)
        if not ok or type(cases) ~= "table" then
            failed = failed + 1
            table.insert(failures,
                file .. " 未返回测试表: " .. tostring(cases))
        else
            for name, fn in pairs(cases) do
                local pok, ferr = pcall(fn)
                if pok then
                    passed = passed + 1
                    print(("PASS %s :: %s"):format(file, name))
                else
                    failed = failed + 1
                    table.insert(failures,
                        ("%s :: %s -> %s"):format(file, name, tostring(ferr)))
                    print(("FAIL %s :: %s"):format(file, name))
                end
            end
        end
    end
end

print(("\n%d passed, %d failed"):format(passed, failed))
for _, msg in ipairs(failures) do
    print("  - " .. msg)
end
os.exit(failed == 0 and 0 or 1)

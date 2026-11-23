import sys
import os
import glob
import re

if len(sys.argv) < 3:
    print("Использование: python update_version.py <старая_версия> <новая_версия>")
    sys.exit(1)

old_v = sys.argv[1]
new_v = sys.argv[2]

# ==================== НАСТРОЙКА ПУТЕЙ И МАСОК ====================
FILES_TO_UPDATE = [
    ('./demo', '*.yaml'),
    ('./demo', '*.yml'),
    ('./demo', '*.bash'),
    ('./docker', '*.bash'),
    ('./docker', 'Dockerfile'),
    ('.', 'pom.xml')
]
# =================================================================

print(f"Рекурсивное обновление версий с {old_v} на {new_v}...")

for directory, mask in FILES_TO_UPDATE:
    search_path = os.path.join(directory, '**', mask)
    found_files = glob.glob(search_path, recursive=True)

    for filepath in found_files:
        if not os.path.isfile(filepath):
            continue

        try:
            with open(filepath, 'r', encoding='utf-8', errors='ignore') as f:
                content = f.read()

            # Стратегия замены в зависимости от расширения файла
            if filepath.endswith(('.yaml', '.yml')):
                # 1. Замена в ключе version:
                pattern_ver = rf'(\bversion\s*:\s*["\']?){re.escape(old_v)}(["\']?)'
                new_content = re.sub(pattern_ver, rf'\g<1>{new_v}\g<2>', content)

                # 2. Замена в именах JAR-артефактов (-1.1.3-jar-with-dependencies.jar)
                pattern_jar = rf'(-){re.escape(old_v)}(-jar-with-dependencies\.jar)'
                new_content = re.sub(pattern_jar, rf'\g<1>{new_v}\g<2>', new_content)

            elif filepath.endswith('.xml'):
                pattern = rf'(<revision>){re.escape(old_v)}(</revision>)'
                new_content = re.sub(pattern, rf'\g<1>{new_v}\g<2>', content)

            else:
                new_content = content.replace(old_v, new_v)

            if content != new_content:
                with open(filepath, 'w', encoding='utf-8') as f:
                    f.write(new_content)
                print(f"✔ Обновлен: {filepath}")
            else:
                print(f"  Пропущен (совпадений не найдено): {filepath}")

        except Exception as e:
            print(f"❌ Ошибка при обработке {filepath}: {e}")

print("Готово!")
